# Design: Fault-tolerant accounts and transactions

Dec 7, 2026 · @Tudor · last updated Dec 19, 2026

> **Single source of truth.** This document is the approved design. Plans, phase walkthroughs and decision notes point to its sections and do not restate them. If code or a plan needs to differ from it, the change is agreed with Tudor first, made here, and listed in section 17.

**Contents:** 1 Introduction · 2 Requirements · 3 System model · 4 Architecture · 5 Partitioning and ownership · 6 Leases, epochs and fencing · 7 Transfer flow · 8 Failover and lifecycle · 9 Coordinator high availability · 10 Data model · 11 API and read consistency · 12 Failure scenarios · 13 Design decisions · 14 Deployment · 15 Evaluation method · 16 Risks, limitations, related work and build order · 17 Change log

## 1. Introduction

The system moves money between accounts correctly while workers crash, pause, or lose their database connection, and moves a failed worker's partitions to a healthy worker within 10 seconds. Correctness of money comes from CockroachDB's serializable transactions; ownership of work comes from leases and epoch fencing stored in the same database.

The 10 s target covers worker crashes, pauses and loss of a worker's database link. It does not cover a worker that the database can reach but the API cannot (a gray failure, section 16).

**Success criterion:** kill a worker in the middle of a transfer; another worker takes over its accounts; the invariant checker shows that no money was lost, created, or moved twice, and a deliberately broken build shows that the checker would have noticed.

### Goals

- Correct transfers under crashes, pauses, network splits and client retries
- Business logic of a failed worker migrates to a live worker automatically
- Every major design decision recorded with alternatives and trade-offs (section 13)
- Measured results: failover time, throughput, latency, behavior under contention, each compared with a no-owner baseline

### Non-goals

- Data migration between databases; the focus is business logic migration
- An own consensus implementation in the core scope (Raft is a stretch goal)
- Kafka, Kubernetes or an actor framework as the core mechanism
- Multi-currency, fees, interest, and production-grade authentication

### Anti-goals

- Many technologies, none proven
- Features that cannot be defended in front of the committee or an interviewer

### Constraints

- Java 25 (LTS), plain JDBC, custom coordinator, self-hosted CockroachDB with at least 3 nodes
- Priorities, in order: reliability, scalability, maintainability
- Architecture and data-flow design due late December 2026

## 2. Requirements

The system serves seven functions and must keep failover under 10 seconds in every test run; every number below is a starting default, to be tuned by measurement.

### Functional requirements

| ID | Requirement |
| --- | --- |
| F1 | Create an account, idempotently; an account may be allowed to go negative (used for the system funding account) |
| F2 | Transfer an amount between two accounts; every request carries an idempotency key |
| F3 | Read an account's current balance |
| F4 | Read an account's transfer history |
| F5 | Create standing orders and run each due occurrence exactly once, including occurrences missed during an outage |
| F6 | When a worker fails, its partitions and their scheduled work move to a live worker without operator action |
| F7 | When a worker joins, partitions are rebalanced onto it (algorithm in section 8) |

### Non-functional requirements

| ID | Requirement | Target |
| --- | --- | --- |
| N1 | Money is never created, lost or moved twice | Zero invariant violations across all fault-injection runs |
| N2 | Failover time: worker crash, pause or database-link loss to first successful transfer on its partitions | Under 10 s in every run; maximum and full distribution reported |
| N3 | Throughput on the test bed (one machine, 3 database nodes) | Measured and reported; no fixed target |
| N4 | Transfer latency without faults | p50, p95, p99 measured and reported |
| N5 | During a failure, correctness wins over availability | Requests may fail with 503, never succeed wrongly |
| N6 | Maintainability | One language, plain JDBC, every component covered by tests |

### Scale assumptions and timing defaults

| Parameter | Default | Reason |
| --- | --- | --- |
| Accounts | 100,000 | Enough rows for realistic contention patterns on a laptop |
| Logical partitions | 64 | Many more than workers, so moving one partition is a small step |
| Workers | 3 (scaling test: 1 to 6) | Smallest number that shows reassignment between survivors |
| Coordinators | 2 (primary and standby) | Removes the coordinator as a single point of failure |
| CockroachDB nodes | 3 | Smallest cluster that survives one node failure |
| Worker lease TTL | 5 s, to be revisited after experiment E1 (section 15) | Must outlast the longest database stall, yet keep failover under 10 s |
| Worker lease renewal interval | TTL / 5 (1 s at a 5 s TTL) | Several renewals fit in one lease at any TTL |
| Worker local deadline margin | TTL / 5 (1 s at a 5 s TTL) | Scales with the TTL, so a short TTL does not leave workers holding after every renewal |
| Coordinator check interval | 0.5 s | Detection adds at most half a second |
| Coordinator grace period G | 3 renewal intervals (3 s at a 5 s TTL) | Gives live workers several renewals after a database stall (section 6) |
| Worker ownership poll interval | 1 s | New owner learns of its partitions within a second |
| API attempt timeout to a worker | 2 s | Bounds how long a request waits on a dead worker |
| API owner map refresh | Every 1 s and after every failed attempt | Routes to the new owner soon after reassignment |
| Failover estimate | Worst case of the listed steps about 7.6 s (section 8); to be measured | Leaves margin under the 10 s target |

## 3. System model

The design assumes crash-recovery processes, an unreliable network, and no trustworthy clocks outside the database; seven invariants define correctness.

### Failure model

- **Processes** (workers, coordinators, API) can crash and restart at any moment, and can pause for any length of time (garbage collection, `docker pause`). A paused process cannot tell that it was paused. Docker Compose restarts any process that exits.
- **Network** messages can be lost, delayed or duplicated, and links can be cut in one or both directions.
- **Database**: at most one of the three CockroachDB nodes fails at a time. With two nodes down the cluster refuses writes; the system then stops rather than give wrong answers. When one node dies, requests to ranges whose leaseholder was on it stall until a new leaseholder takes over; CockroachDB's documentation says this should take a few seconds. Experiment E1 (section 15) measures it on the test bed.
- **Clocks**: worker and coordinator clocks are not trusted to agree. Lease expiry is decided by the database's own time (`now()` inside a transaction). A worker measures its own deadline with a monotonic clock. CockroachDB itself requires its nodes to stay within its maximum clock offset and shuts down a node that drifts further.
- **Timestamps and order**: `now()` is fixed when a transaction starts and says nothing about commit order, so the design never uses it to order events. Commit order is checked with commit timestamps (section 15).
- **No Byzantine faults**: components may fail, but they do not lie or act maliciously.

### Invariants

| ID | Invariant | How it is checked |
| --- | --- | --- |
| I1 | Ledger entries sum to zero; total money never changes | Sum of all entries and all balances after every run |
| I2 | Each account's balance equals the sum of its entries | Per-account comparison |
| I3 | A transfer is applied at most once | Each idempotency key has exactly 0 or 2 entries |
| I4 | A transfer confirmed to the client is never lost | Every APPLIED response in the client log exists in the database |
| I5 | No account goes negative unless it is allowed to | Scan of balances |
| I6 | In commit-timestamp (serialization) order, every transfer falls inside the epoch of the source partition that it read | Each transfer's commit timestamp lies after the ownership change that granted its epoch and before the next one (section 15) |
| I7 | Each due standing-order occurrence is processed exactly once | Every (order, due date) up to the end of the run has exactly one run record, and each APPLIED run has exactly one transfer |

## 4. Architecture overview

Four kinds of process share one CockroachDB cluster, and all coordination state (leases, owners, epochs) lives in that cluster, so any process can die without losing state.

```mermaid
flowchart LR
    Client(["Clients<br/>retry with same key,<br/>rotate API instances"])

    subgraph APIs["API (stateless, 2 instances)"]
        A1["API 1"]
        A2["API 2"]
    end

    subgraph Workers["Workers (own partitions)"]
        W1["Worker 1<br/>partitions 0-21<br/>per-account queues"]
        W2["Worker 2<br/>partitions 22-42<br/>per-account queues"]
        W3["Worker 3<br/>partitions 43-63<br/>per-account queues"]
    end

    subgraph Coord["Coordinator"]
        CP["Primary<br/>holds leader lease"]
        CS["Standby<br/>waits for lease"]
    end

    subgraph DB["CockroachDB cluster (3 nodes, serializable)"]
        LEDGER[("Ledger tables<br/>accounts, transfers, entries,<br/>standing_orders, scheduled_runs")]
        CTRL[("Control tables<br/>workers, partitions,<br/>ownership_history, leader")]
    end

    Client -->|"1. transfer + idempotency key"| A1
    Client -.->|"on failure, same key"| A2
    A1 -->|"2. forward to owner of source account"| W1
    W1 -->|"3. one transaction: epoch check,<br/>key lookup, entries, balances"| LEDGER
    A1 -.->|"owner map (cached)"| CTRL
    A1 -.->|"account and order creation,<br/>balance and history reads"| LEDGER
    W1 -.->|"standing-order runs"| LEDGER

    W1 -.->|"renew lease every TTL / 5"| CTRL
    W2 -.->|"renew lease every TTL / 5"| CTRL
    W3 -.->|"renew lease every TTL / 5"| CTRL

    CP -->|"expire dead workers, drain,<br/>raise epoch, reassign, record history"| CTRL
    CS -.->|"try to take leader lease"| CTRL
```

Solid arrows carry transfers and ownership changes; dotted arrows are background traffic or fallback paths. Workers never talk to the coordinator directly: both read and write the control tables, which removes one network path that could fail.

### Components

| Component | Responsibility | State it keeps | Instances |
| --- | --- | --- | --- |
| API | Authenticates, validates, finds the owner of the source account, forwards with a 2 s attempt timeout, retries on NOT\_OWNER and timeouts, serves creations and reads | Cached owner map, rebuilt from the database on start and refreshed every 1 s and after every failed attempt | 2 in the test bed; clients switch between them (section 8) |
| Worker | Runs transfers through one queue per source account; runs standing orders for the partitions it owns; renews its lease; drains on shutdown | In memory only: held (partition, epoch) pairs and per-account queues, lost on a crash and rebuilt empty | 3; Docker Compose restarts one that exits |
| Coordinator | Detects expired worker leases, raises epochs, assigns, rebalances and drains partitions, records every ownership change | None outside the database | 2 (primary, standby) |
| CockroachDB | Stores ledger and control tables; replicates every write to 3 nodes; serializable transactions | All durable state | 3 nodes |

## 5. Partitioning and ownership

Accounts are split into 64 fixed logical partitions, each owned by exactly one worker at a time; the owner of the source account runs each transfer through a queue for that account.

### How an account maps to an owner

1. At creation, an account gets `partition_id = Math.floorMod(id.hashCode(), 64)`, where `id` is the account's `UUID`. It is stored in the `accounts` row and never changes, so no other component needs to recompute it.
2. The `partitions` table holds, for each partition, its current owner and its epoch (a counter raised on every ownership change).
3. The API caches the partition-to-owner map. A transfer goes to the owner of the **source** account's partition.

The partition count is fixed because changing it would move accounts between partitions, which is data migration, a non-goal. With 64 partitions and 3 workers, a failure moves about 21 small units that can be spread over the survivors.

### Transfers between partitions

Most transfers touch two partitions, because the two accounts hash to different places. The rule is: **the owner of the money being spent decides**. The owner of the source account runs the whole transfer as one CockroachDB transaction that debits the source and credits the destination, and checks only the source partition's epoch.

Checking the destination's epoch would add nothing. Fencing works by comparing the epoch a worker holds with the stored one, and the source owner holds no epoch for the destination. A credit cannot overdraw an account, and serializable isolation orders concurrent credits safely, so transfers into a partition that is failing over still succeed.

This rule does nothing for a **hot destination**: credits from many partitions still collide on its balance row, and no owner controls them. Section 15 measures this case separately.

### Per-account queue

- A worker keeps one FIFO queue per source account it has requests for, and runs at most one transaction per source account at a time. Requests for different accounts run in parallel. Standing-order runs (section 7) wait in the same queue.
- The owner reads the source row with a plain `SELECT`, not `SELECT ... FOR UPDATE`: the queue already allows only one transaction per source account on this worker.
- **Retries attach.** A request whose key is already queued with the same payload does not queue again; it waits for the queued entry's result. Same key with a different payload gets 409 at once.
- **Deadlines.** Each request carries the time left in the API's 10 s window. An entry whose deadline passes before its transaction starts is dropped with 503; a transaction already running is never cut off.
- Each worker's queues are bounded (1,000 requests in total, to be tuned). When full, the worker answers 503 and the client retries with the same key.
- **Partition loss.** When a transaction sees a newer epoch, or the ownership poll no longer lists a partition, the worker answers NOT\_OWNER to every queued entry of that partition at once; the API forwards them to the new owner.
- Queues live only in memory. If the worker dies, queued requests are lost; their clients time out and retry with the same key at the new owner. Nothing is confirmed to a client before it commits.
- **Batching (optional, outside the core success criteria).** When switched on, the worker takes up to 16 queued client transfers of one account (to be tuned) and runs them in one transaction: one epoch check, then each transfer in queue order. Keys are unique within a batch, because retries attach. A transfer whose key already exists, whose account does not exist, or whose funds are insufficient gets its own result and writes nothing else; the rest of the batch continues. Only an epoch mismatch, 40001 or an unknown commit result affects the whole batch, which is then retried or rejected whole. Standing-order runs are never batched.

### Hypotheses tested in section 15

- **H1 (core):** on a hot-source workload, ownership with per-account queues, batching off, gives fewer serialization retries per applied transfer and higher throughput than the no-owner baseline, which locks the source row with `SELECT ... FOR UPDATE`.
- **H1b (optional):** batching raises throughput further.
- **H2:** on a hot-destination workload, ownership gives no gain, because the contention is on a row the owner does not control.
- **H3:** the no-owner baseline fails over faster, because it has no lease to wait out.

If H1 does not hold, the thesis reports that ownership buys only a single, fenced home for per-partition logic, at the cost of H3.

### What owners give that SKIP LOCKED does not

Without owners, any worker could claim due standing orders with `SELECT ... FOR UPDATE SKIP LOCKED`, which CockroachDB supports. Locks of a crashed worker are released once CockroachDB abandons its transaction (time to be measured), so scheduled work would still run exactly once with the run record of section 7. What this does not give:

- **Per-account order and batching.** Without owners, two transfers from one account can run on two workers and collide; with an owner they wait in one queue and can share one transaction.
- **One home for per-partition in-memory state**, such as the queues.
- **A defined handover.** Ownership changes at a known moment (the epoch change), so a stale actor is fenced and failover time is measurable.

The no-owner design with `SKIP LOCKED` is the baseline in section 15, not a straw man: it also locks each source row with SELECT ... FOR UPDATE, so transfers from one account wait their turn in the database instead of retrying. It is simpler, and H3 expects it to fail over faster.

### What migrates when workers are stateless

Data never moves. What moves is the **right to act for a partition**, granted by its epoch:

- handling transfers whose source account is in the partition, with its per-account queues, rebuilt empty on the new owner;
- running the partition's standing orders, including occurrences missed during the outage;
- any later per-partition logic.

The old owner loses this right at the epoch change, even if it is still running. The fencing check makes the loss take effect in the database, not only in the old owner's memory.

The layering is deliberate: the database guarantees the money invariants (I1 to I5); leases and epochs guarantee single ownership (I6). A bug in ownership can cost availability, never money.

## 6. Leases, epochs and fencing

Leases decide when ownership moves (liveness); epochs checked inside every transaction decide whether a write is allowed (safety). Timing can be wrong without breaking money or ownership, because only the epoch check guards writes.

### Worker lease

- On start, a worker inserts a row into `workers` with a fresh `worker_id` (a new UUID per process start) and `lease_expires_at = now() + TTL`.
- Every renewal interval (TTL / 5) it renews: `UPDATE workers SET lease_expires_at = now() + TTL WHERE worker_id = $me`. The row's existence, not its expiry time, is the worker's right to keep its partitions: a worker may renew an expired lease until the coordinator deletes its row.
- The worker keeps a local deadline: the monotonic time when it sent the last successful renewal, plus the TTL, minus a margin of TTL / 5. After the deadline it **holds**: it starts no new transactions (queued requests wait, or are dropped at their deadlines) but keeps trying to renew. A later successful renewal ends the hold.
- If a renewal changes zero rows, the coordinator has deleted the row: the worker drops all partitions and exits. Docker Compose restarts it, and it registers again with a new `worker_id`.
- Only the epoch check below guarantees safety; the hold just avoids work that would be rejected anyway.

### Database stalls and the grace rule

All renewals write the same `workers` table, so if that table's range loses its leaseholder, every worker's renewal stalls at once. Two rules keep a stall longer than the TTL from removing every worker; both are needed.

- **Renewal while the row exists.** The coordinator deletes a worker's row only if `lease_expires_at < now()`; a renewal needs only the row. Both are serializable transactions on the same row, so one wins. If the renewal commits first, the delete's condition is false and the reassignment rolls back. If the delete commits first, the renewal changes zero rows and the worker exits.
- **Coordinator grace rule.** Renewal alone fails if the coordinator deletes rows the moment the database recovers, before workers renew. So the coordinator keeps `healthy_since`: the monotonic time since which all its checks succeeded with no gap longer than 1 s (two check intervals). It expires a worker only when `healthy_since` is at least the grace period G old (3 renewal intervals; 3 s at a 5 s TTL).
  - Its check reads the `workers` table, so a stall of that range also stalls the check and resets `healthy_since`.
  - A newly elected coordinator sets `healthy_since` at the moment it becomes leader, so it also waits G before expiring anyone.
  - A coordinator whose own leader lease expired during the stall either keeps leadership by renewing (section 9) or loses it to the standby; either way its gap resets `healthy_since`, and the new or continuing leader waits G.

Cost: after a database stall or a coordinator failover, a dead worker is detected up to G later. A single worker failure is not affected (section 8). E1 measures the stall; the TTL and G are set from it.

```mermaid
sequenceDiagram
    autonumber
    participant W as Worker (alive)
    participant DB as CockroachDB
    participant CO as Coordinator

    W->>DB: renew lease (ok)
    CO->>DB: check (ok)
    Note over DB: node holding the workers range lease dies
    W-xDB: renewals stall
    CO-xDB: checks stall
    Note over W: local deadline passes: Holding, no new transactions
    Note over DB: new leaseholder; the stall outlasted the TTL
    CO->>DB: check succeeds, W's lease looks expired
    Note over CO: gap detected: healthy_since reset, no expiry for G
    W->>DB: renew (row exists, lease expired)
    DB-->>W: 1 row, lease extended
    W->>W: leave Holding, resume transfers
    CO->>DB: check after G: W's lease valid, nothing to expire
    opt a worker that really died during the stall
        Note over CO: no renewal arrives; after G its lease is still expired
        CO->>DB: one transaction: delete its row, reassign its partitions
    end
```

A live worker survives the stall because the coordinator waits G after its own gap, and the worker's renewal succeeds while its row exists; a worker that really died is still removed, G later than usual.

### Ownership change

The coordinator handles each dead worker in **one transaction**, so a crash halfway leaves nothing behind:

```sql
-- one transaction per dead worker
SELECT holder, epoch FROM coordinator_leader WHERE id = 1;            -- must be me, my epoch
DELETE FROM workers WHERE worker_id = $dead AND lease_expires_at < now();  -- 0 rows: roll back
-- for each partition of the dead worker:
UPDATE partitions SET owner_worker = $new, epoch = epoch + 1 WHERE partition_id = $p;
INSERT INTO ownership_history (partition_id, epoch, owner_worker) VALUES ($p, $newEpoch, $new);
```

If the `DELETE` changes zero rows, the worker renewed in the meantime, and the transaction rolls back. The coordinator starts this transaction only when the grace rule allows. Rebalancing moves use the same statements without the `DELETE`. Each worker polls `SELECT partition_id, epoch FROM partitions WHERE owner_worker = $me` every 1 s and keeps the (partition, epoch) pairs it finds.

### Fencing check

Every transfer transaction starts by reading the source partition's epoch and aborts if it differs from the epoch the worker holds:

```sql
SELECT epoch FROM partitions WHERE partition_id = $p;  -- must equal held epoch
```

**Why this is enough:** the epoch read and the coordinator's epoch update are both inside serializable transactions, so CockroachDB orders them one before the other. If the transfer comes first, the old worker was still the owner when it committed. If the update comes first, the transfer sees the new epoch and aborts. A worker that wakes from a long pause therefore cannot commit with an old epoch, whatever its clock says.

**What fencing does not promise.** It guarantees serialization order, not wall-clock order. A worker paused in the middle of a transaction can resume after the reassignment and still commit, if CockroachDB can serialize it before the epoch change. Money stays correct, and I6 holds in commit-timestamp order, but the old owner's write lands later in real time than the new owner's start. Experiment E2 (section 15) checks this behavior.

Each committed transfer records the `worker_id` and `epoch` that wrote it, and each ownership change writes an `ownership_history` row. Comparing their commit timestamps checks I6 (section 15).

### Worker lifecycle

```mermaid
stateDiagram-v2
    [*] --> Registered: insert workers row
    Registered --> Owning: poll finds assigned partitions
    Owning --> Owning: renew lease every TTL / 5
    Owning --> Owning: partition added or removed
    Owning --> Fenced: transaction sees newer epoch
    Fenced --> Owning: drop that partition and its queued requests
    Owning --> Holding: local deadline passes
    Holding --> Owning: renewal succeeds (row still exists, even if expired)
    Holding --> Stopped: renewal changes 0 rows (row deleted)
    Owning --> Stopped: renewal changes 0 rows (row deleted)
    Registered --> Stopped: renewal changes 0 rows (row deleted)
    Stopped --> [*]: exit; Docker Compose restarts it with a new worker_id
```

In the Holding state the worker starts no transactions but keeps renewing; queued requests wait or are dropped at their deadlines.

### Timing rules

| Rule | Default | Why |
| --- | --- | --- |
| Renewal interval a fifth of the TTL | 1 s at a 5 s TTL | Several missed renewals are tolerated before a worker is declared dead |
| Local deadline margin a fifth of the TTL | 1 s at a 5 s TTL | The worker holds before the coordinator acts, without holding after every renewal |
| TTL longer than the longest database stall | Set after E1 | A database hiccup must not expire every worker |
| Grace period after any coordinator gap or election | 3 renewal intervals | Workers renew before the coordinator may expire them |
| Lease expiry judged by database time only | `now()` in SQL | Worker and coordinator clocks never need to agree |
| Safety independent of all timings | Epoch check | A wrong timeout costs availability, never correctness |

## 7. Transfer flow

A transfer waits its turn in its source account's queue, then runs as one serializable transaction that checks the epoch, looks up the idempotency key, and writes the transfer, two ledger entries and two balances together; every retry is safe because it repeats the key lookup first.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as API
    participant W as Owner of source partition
    participant DB as CockroachDB

    C->>A: POST /transfers (Idempotency-Key)
    A->>A: validate, find owner of source partition
    A->>W: forward request (2 s attempt timeout)
    W->>W: enqueue on source account, wait for turn
    W->>DB: BEGIN (serializable)
    W->>DB: read source partition epoch
    alt epoch differs from held epoch
        W->>DB: ROLLBACK
        W-->>A: NOT_OWNER
        A->>A: refresh owner map, retry (same key)
    else epoch matches
        W->>DB: look up idempotency key
        alt key exists, same payload
            W->>DB: ROLLBACK
            W-->>A: stored result
        else key exists, other payload
            W->>DB: ROLLBACK
            W-->>A: KEY_CONFLICT (409)
        else new key
            W->>DB: read both accounts
            alt an account does not exist
                W->>DB: ROLLBACK
                W-->>A: UNKNOWN_ACCOUNT (404)
            else insufficient funds
                W->>DB: insert transfer (status INSUFFICIENT_FUNDS)
                W->>DB: COMMIT
                W-->>A: result
            else enough funds
                W->>DB: insert transfer (APPLIED, worker_id, epoch)
                W->>DB: insert 2 entries (-amount, +amount)
                W->>DB: update 2 balances (smaller account id first)
                W->>DB: COMMIT
                W-->>A: result
            end
        end
    end
    A-->>C: response
```

A rejected transfer (insufficient funds) is stored under its key, so a retry returns the same answer even if the account is funded later. A request naming an unknown account is not stored. With batching on, one transaction carries several queued transfers through the same steps (section 5).

### Database errors and retries

| Error | Meaning | Action |
| --- | --- | --- |
| SQLState 40001 | Serialization conflict; nothing was written | Retry the whole transaction with exponential backoff and jitter, up to 10 attempts |
| 40001 on the 10th attempt | Contention did not clear | Return RETRY\_EXHAUSTED; the API answers 503 and the client retries with the same key |
| SQLState 40003 or connection lost during COMMIT | Commit result unknown | Retry; the key lookup returns the stored result if the first attempt committed |
| SQLState 23505 on `transfers.idem_key` or `accounts.create_key` | Another request with the same key committed first | Retry; the key lookup returns its result (for account creation, the existing account id) |
| Epoch mismatch | This worker no longer owns the partition | Return NOT\_OWNER; the API refreshes its map and forwards again |

The API waits at most 2 s for each attempt. It retries NOT\_OWNER, timeouts and connection failures, refreshing its owner map after each, for up to 10 s in total, then returns 503 with `Retry-After`. Each attempt carries the time left in the 10 s window. A retry of a request that is still queued attaches to the queued entry instead of queuing again (section 5).

### Standing orders

- **Creation:** `POST /standing-orders` (section 11) with source, destination, amount, frequency (DAILY, WEEKLY or MONTHLY) and first date. Monthly orders must start on day 1 to 28, so every month has the date.
- **"Today"** is the Europe/Bucharest calendar date of the database's time: `(now() AT TIME ZONE 'Europe/Bucharest')::DATE`. Worker clocks are never used. The time zone is configuration (Europe/Bucharest by default), which lets tests place midnight inside a fault.
- **Selection:** every 1 s, the owner selects orders in its partitions with `next_run_date <= today`, oldest first. Using `<=` picks up occurrences missed during an outage, including one that spans midnight.
- **One occurrence, one transaction:** epoch check; insert a `scheduled_runs` row for (order, due date), whose primary key forbids a second run; the transfer, under the system key `sys:<order_id>:<due_date>`; the run's status; and `next_run_date` advanced by one period. Runs wait in the source account's queue like client transfers, but are never batched.
- **Catch-up:** after an outage, each missed occurrence runs once, oldest first, one transaction each, until `next_run_date` is after today.
- **Insufficient funds:** the run is recorded as INSUFFICIENT\_FUNDS and the order advances to its next date. There is no retry.
- **Key separation:** the API rejects client keys that start with `sys:` (400), so a client cannot take a system key. Exactly-once does not depend on the key: the `scheduled_runs` primary key enforces it (I7).

When a partition moves, the new owner runs the same selection. An occurrence the old owner committed has already advanced `next_run_date`, so it is not selected again; one the old owner did not commit runs once on the new owner.

```mermaid
sequenceDiagram
    autonumber
    participant W as Owner of the source partition
    participant Q as Source account's queue
    participant DB as CockroachDB

    loop every 1 s
        W->>DB: select orders in my partitions with next_run_date <= today, oldest first
    end
    W->>Q: enqueue run (order, due date)
    Q-->>W: its turn (after earlier client transfers of the account)
    W->>DB: BEGIN; epoch check
    W->>DB: insert scheduled_runs (order, due date)
    alt row already exists
        DB-->>W: unique violation
        W->>DB: ROLLBACK (already run)
    else new occurrence
        W->>DB: transfer under key sys:order:date, or INSUFFICIENT_FUNDS
        W->>DB: advance next_run_date by one period
        W->>DB: COMMIT
    end
    Note over W,DB: if next_run_date is still <= today, the next selection runs the next missed occurrence (catch-up)
```

## 8. Failover and lifecycle flows

When a worker stops renewing, its lease expires after the TTL, the coordinator moves all its partitions to survivors in one transaction, and client retries are deduplicated by their idempotency keys; the worst case of the listed steps is about 7.6 s.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as API
    participant W1 as Worker 1 (old owner)
    participant CO as Coordinator
    participant DB as CockroachDB
    participant W2 as Worker 2 (new owner)

    W1->>DB: renew lease (every 1 s)
    C->>A: transfer (key k)
    A->>W1: forward (2 s attempt timeout)
    Note over W1: crash or pause mid-transfer
    Note over DB: uncommitted transaction of W1 is aborted
    A->>A: attempt times out, refresh owner map, retry
    Note over DB: W1 lease expires after the TTL
    CO->>DB: find expired workers (every 0.5 s)
    CO->>DB: one transaction: delete W1 row; per partition epoch e to e+1, owner W2, history row
    W2->>DB: poll ownership (every 1 s)
    DB-->>W2: partition p, epoch e+1
    W2->>DB: resume standing orders of p, with catch-up

    opt W1 wakes from a pause
        W1->>DB: transaction with epoch e
        DB-->>W1: epoch is e+1, abort (fenced)
        W1->>DB: renew lease
        DB-->>W1: 0 rows, lease lost, exit and restart
    end

    A->>W2: forward to new owner (same key k)
    W2->>DB: look up key k
    alt first attempt had committed
        DB-->>W2: stored result
    else first attempt never committed
        W2->>DB: apply transfer once
    end
    W2-->>A: result
    A-->>C: response
```

### Failover time budget

| Step | Worst case |
| --- | --- |
| Crash right after a successful renewal, until the lease expires | 5 s (the TTL) |
| Coordinator notices the expired lease | 0.5 s |
| Reassignment transaction commits | Under 0.1 s (to be measured) |
| New owner's poll picks up the partition | 1 s, overlapping the next step |
| API attempt to the dead worker times out; the map is refreshed | Up to 2 s |
| **Worst case of the listed steps** | **About 7.6 s** |

A crash halfway between renewals expires about 0.5 s sooner. All values are estimates until section 15 measures them; queue waits and 40001 retries on the new owner come on top. If E1 forces a longer TTL, this budget grows by the same amount. After a database stall or a coordinator failover, detection can take up to the grace period G longer (section 6); a single worker failure is not affected.

### Rebalancing (F7)

- **Dead worker:** in its single reassignment transaction, each partition goes to the live worker that owns the fewest partitions at that moment. If no live worker exists, the partition's epoch is still raised, with `owner_worker = NULL` and a history row with no owner.
- **Joining worker:** on every check, if the most-loaded worker owns at least two partitions more than the least-loaded one, the coordinator moves one partition from the first to the second. One move per check (0.5 s) keeps each handover small.
- **Unowned partitions:** on every check, the coordinator assigns each partition with `owner_worker = NULL` to the least-loaded live worker, all in one transaction. For a NULL owner the API answers 503 with `Retry-After` at once; for a dead owner, after its attempt times out.
- **Only the coordinator writes ownership.** Workers never change `partitions` themselves; they only read it. Every ownership change raises the epoch and writes a history row in the same transaction.

### Planned partition move

A planned move (rebalancing or a drain) needs no lease to expire, so the gap is short: about one ownership poll plus one API retry (to be measured). A worker that receives a request for a partition it does not hold re-reads that partition's row once before answering NOT\_OWNER, so a new owner does not wait for its next poll.

```mermaid
sequenceDiagram
    autonumber
    participant CO as Coordinator
    participant DB as CockroachDB
    participant W1 as Old owner
    participant A as API
    participant W2 as New owner

    CO->>DB: one transaction: check leader epoch; partition p epoch e to e+1, owner W2; history row
    A->>W1: transfer for partition p
    W1->>DB: transaction reads epoch e+1
    DB-->>W1: mismatch, abort
    W1-->>A: NOT_OWNER (also to every queued entry of p)
    A->>DB: refresh owner map
    A->>W2: forward (same key)
    W2->>DB: p not held yet: re-read p's row
    DB-->>W2: owner W2, epoch e+1
    W2->>DB: transfer with epoch e+1
    W2-->>A: result
```

### Cold start

1. Setup creates the schema and 64 `partitions` rows with `owner_worker = NULL` and epoch 0, and no history rows. No transfer can carry epoch 0, because no worker ever holds it.
2. Processes may start in any order. Workers register and poll; the API starts with an empty owner map and answers 503 for unowned partitions.
3. A coordinator that becomes leader waits the grace period G (section 6), then assigns all unowned partitions to the registered workers, least-loaded first, in one transaction (epoch 0 to 1, one history row each).
4. Workers that register later receive partitions through rebalancing, one move per check. With 3 workers registering a few seconds apart, the cluster balances in about 20 s (to be measured).

### Graceful shutdown

A deploy should not cost a lease timeout per worker. On SIGTERM a worker asks to be drained; the coordinator moves its partitions as planned moves, so only short handover gaps remain.

```mermaid
sequenceDiagram
    autonumber
    participant D as Docker
    participant W1 as Stopping worker
    participant DB as CockroachDB
    participant CO as Coordinator
    participant W2 as Other workers

    D->>W1: SIGTERM
    W1->>DB: set draining = true on its workers row
    Note over W1: keeps serving and renewing until its partitions are gone
    CO->>DB: check sees a draining worker
    CO->>DB: one transaction: move all its partitions to the least-loaded live workers (epoch +1, history rows)
    W2->>DB: poll or re-read: new partitions
    W1->>DB: next transaction or poll: owns nothing
    W1-->>W1: NOT_OWNER to every queued entry
    W1->>DB: delete own workers row
    W1->>D: exit 0
    Note over D,W1: if it has not exited after the stop grace period (30 s), Docker kills it and normal failover applies
```

- If no other live worker exists, the drained partitions become unowned (`owner_worker = NULL`) until a worker registers.
- A coordinator on SIGTERM sets its leader lease to expire now, so the standby takes over at its next attempt (within 0.5 s) instead of after the TTL.
- An API instance on SIGTERM stops accepting connections and finishes requests in progress; clients switch to the other instance.

### API failure

The API keeps no state that matters: its owner map is a cache rebuilt from the database. The test bed runs two API instances and no load balancer; each client holds both addresses.

- **Client contract:** every retry keeps the same idempotency key. On a connection failure or a timeout of 12 s (longer than the API's 10 s window), the client retries on the other API instance. Retries use exponential backoff with jitter and honour `Retry-After`.
- A request in flight when its API instance dies may still be queued at a worker, or may already have committed. The retry reaches the worker through the other instance and either attaches to the queued entry or finds the stored result, so it applies at most once.
- A creation request (`POST /accounts`, `POST /standing-orders`) is protected the same way by its `create_key`.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A1 as API 1
    participant A2 as API 2
    participant W as Owner
    participant DB as CockroachDB

    C->>A1: transfer (key k)
    A1->>W: forward
    Note over A1: crash
    W->>DB: transfer commits, or still waits in the queue
    C-xA1: connection reset or 12 s timeout
    C->>A2: retry after backoff (same key k)
    A2->>W: forward
    alt k still queued
        W->>W: attach to the queued entry
    else k already committed
        W->>DB: key lookup returns the stored result
    end
    W-->>A2: result
    A2-->>C: response
```

## 9. Coordinator high availability

Two coordinators compete for one fenced leader lease in the database; only the holder may change ownership, and workers keep serving their partitions while no coordinator is alive.

- The leader lease is one row: `coordinator_leader(id = 1, holder, epoch, lease_expires_at)`.
- The leader renews it every 1 s with a 5 s TTL, with the condition holder = me and epoch = my epoch. Like a worker, it may renew an expired lease until the standby takes it; both updates hit the same row, so one wins.
- Every 0.5 s the standby tries to take it: `UPDATE coordinator_leader SET holder = $me, epoch = epoch + 1, lease_expires_at = now() + INTERVAL '5s' WHERE id = 1 AND lease_expires_at < now()`. One changed row means it is now leader.
- Every reassignment transaction first checks that `holder = $me AND epoch = $myEpoch`. A deposed leader that wakes from a pause fails this check and cannot move partitions, so two coordinators can never act at once.
- The coordinator keeps no state outside the database, so the new leader starts work on its first check with nothing to recover.

```mermaid
sequenceDiagram
    autonumber
    participant P as Coordinator primary
    participant DB as CockroachDB
    participant S as Coordinator standby

    P->>DB: renew leader lease (epoch 7)
    S->>DB: try take lease
    DB-->>S: 0 rows (lease still valid)
    Note over P: crash or pause
    Note over DB: leader lease expires after 5 s
    S->>DB: try take lease
    DB-->>S: 1 row: holder S, epoch 8
    S->>DB: expire dead workers, reassign (checks epoch 8)
    opt old primary wakes up
        P->>DB: reassign (checks epoch 7)
        DB-->>P: holder is S, abort
        P->>P: become standby
    end
```

**Effect of a coordinator outage:** transfers continue on every live worker, because workers renew their own leases in the database. Only reassignment waits. If a worker also dies while no coordinator is alive, its partitions stay unavailable until a coordinator returns; money stays correct throughout.

## 10. Data model

Nine tables in one CockroachDB database: five for the ledger and standing orders, four for control. Money is an `INT8` count of minor units (bani) in a single currency; no floating point anywhere.

```mermaid
erDiagram
    PARTITIONS ||--o{ ACCOUNTS : contains
    PARTITIONS ||--o{ OWNERSHIP_HISTORY : "changes recorded in"
    WORKERS |o--o{ PARTITIONS : owns
    ACCOUNTS ||--o{ ENTRIES : has
    TRANSFERS ||--o{ ENTRIES : "produces 0 or 2"
    ACCOUNTS ||--o{ TRANSFERS : "source of"
    ACCOUNTS ||--o{ STANDING_ORDERS : "source of"
    STANDING_ORDERS ||--o{ SCHEDULED_RUNS : "runs as"
    SCHEDULED_RUNS |o--o| TRANSFERS : "creates"

    ACCOUNTS {
        uuid id PK
        string create_key UK
        int partition_id FK
        int8 balance
        bool allow_negative
        timestamptz created_at
    }
    TRANSFERS {
        string idem_key PK
        uuid from_id FK
        uuid to_id FK
        int8 amount
        string status
        string worker_id
        int8 epoch
        timestamptz created_at
    }
    ENTRIES {
        uuid id PK
        string idem_key FK
        uuid account_id FK
        int8 amount
        timestamptz created_at
    }
    STANDING_ORDERS {
        uuid id PK
        string create_key UK
        uuid from_id FK
        uuid to_id FK
        int8 amount
        string frequency
        date next_run_date
    }
    SCHEDULED_RUNS {
        uuid order_id PK
        date due_date PK
        string status
        string transfer_key FK
    }
    PARTITIONS {
        int partition_id PK
        string owner_worker FK "null while unowned"
        int8 epoch "0 at setup"
    }
    OWNERSHIP_HISTORY {
        int partition_id PK
        int8 epoch PK
        string owner_worker "null if no live worker"
    }
    WORKERS {
        string worker_id PK
        string address
        timestamptz lease_expires_at
        timestamptz started_at
        bool draining
    }
    COORDINATOR_LEADER {
        int id PK
        string holder
        int8 epoch
        timestamptz lease_expires_at
    }
```

### Table notes

| Table | Notes |
| --- | --- |
| `accounts` | `balance` is kept in the row for fast checks and must always equal the sum of the account's entries (I2). `create_key` (`NOT NULL UNIQUE`) holds the idempotency key of `POST /accounts`. `partition_id` is set at creation (section 5). `created_at` defaults to `now()`. Index on `partition_id`. |
| `transfers` | One row per idempotency key, including rejected transfers. `status` is APPLIED or INSUFFICIENT\_FUNDS. Client keys never start with `sys:`; system keys always do. `worker_id` and `epoch` record who wrote it, for checking I6. Kept forever; it is the audit trail. `created_at` is informational only: it is the transaction's start time, not its commit order. |
| `entries` | Append-only. An applied transfer has exactly two rows, `-amount` and `+amount`. Index on `(account_id, created_at)` for history reads. |
| `standing_orders` | `create_key` holds the idempotency key of `POST /standing-orders`. `next_run_date` advances in the same transaction as each run. Index on `next_run_date`. |
| `scheduled_runs` | Primary key (order\_id, due\_date): an occurrence can be recorded only once (I7). `status` is APPLIED or INSUFFICIENT\_FUNDS. |
| `partitions` | 64 rows created at setup with epoch 0 and no owner (section 8, cold start). `owner_worker` is null while a partition waits for an owner. |
| `ownership_history` | One row per ownership change, written in the same transaction as the epoch change; the owner is empty when no live worker could take the partition. Its commit timestamp marks when that epoch began (I6). |
| `workers` | One row per running worker process; the coordinator deletes the row when its lease expires, and a draining worker deletes its own row once it owns nothing. The draining flag is set on shutdown (section 8). |
| `coordinator_leader` | Exactly one row. |

### Which plan builds which table

| Plan | Tables and columns |
| --- | --- |
| 1 (Task 1) | `accounts` with every column above and the `partition_id` index; `transfers` without `worker_id` and `epoch`; `entries` with the `(account_id, created_at)` index |
| 2 | `worker_id` and `epoch` on `transfers`; the four control tables; `standing_orders` and `scheduled_runs` |

## 11. API and read consistency

Six HTTP endpoints; every write is idempotent, writes and balances are strongly consistent, and history may be a few seconds stale in exchange for cheaper reads.

Every request carries `Authorization: Bearer <token>` (a minimal shared-token check, not a thesis focus). Every write carries an `Idempotency-Key` header; keys starting with `sys:` are reserved for the system. Amounts are integers in minor units.

| Endpoint | Purpose | Served by | Consistency |
| --- | --- | --- | --- |
| `POST /accounts`; body `{"allowNegative"}` | Create an account (F1); a repeated key returns the same account id | API, direct to database | Strong |
| `POST /transfers`; body `{"from", "to", "amount"}` | Transfer (F2) | Owner of source partition | Strong, serializable |
| `POST /standing-orders`; body `{"from", "to", "amount", "frequency", "firstDate"}` | Create a standing order (F5); a repeated key returns the same order id | API, direct to database | Strong |
| `GET /accounts/{id}/balance` | Current balance (F3) | API, direct to database | Strong: reflects every confirmed transfer |
| `GET /accounts/{id}/entries?limit=` | History (F4) | API, direct to database | Follower read (`AS OF SYSTEM TIME follower_read_timestamp()`): a few seconds stale, served by the nearest replica |
| `GET /standing-orders/{id}` | Order and its runs | API, direct to database | Strong |

Reads and creations never go through a worker: they need no owner and keep working during failover.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as API
    participant DB as CockroachDB

    C->>A: POST /accounts (Idempotency-Key)
    A->>DB: one transaction: look up create_key; if new, insert account with partition_id = hash(id) mod 64
    DB-->>A: account id (new, or the one created earlier with this key)
    A-->>C: 200 {id}
    C->>A: GET /accounts/{id}/balance
    A->>DB: SELECT balance (strong read)
    DB-->>A: balance
    A-->>C: 200 {balance}
    C->>A: GET /accounts/{id}/entries
    A->>DB: SELECT entries AS OF SYSTEM TIME follower_read_timestamp()
    DB-->>A: entries, a few seconds stale
    A-->>C: 200 [entries]
```

`POST /standing-orders` follows the same path as `POST /accounts`, with its own `create_key`.

### Account creation (D16)

- `UUID Accounts.create(String createKey, boolean allowNegative)`. The `create_key` is the request's `Idempotency-Key`.
- One transaction: look up `create_key`. If it exists with the same `allowNegative`, return that account's id; with a different `allowNegative`, it is a key conflict (409, as the creation endpoints' rules below say). Otherwise generate a random `UUID`, compute `partition_id` (section 5) and insert the row with balance 0.
- Two requests with the same new key at the same moment can both miss the lookup. The unique constraint makes one insert fail with 23505; its retry (section 7) finds the key and returns the existing id. Nothing is created twice.

### Responses for `POST /transfers`

| HTTP status | Body or meaning | Client should |
| --- | --- | --- |
| 200 | `{"status":"APPLIED"}` | Done |
| 422 | `{"status":"INSUFFICIENT_FUNDS"}` | Done; repeating the key returns the same answer |
| 400 | Missing key, key starting with `sys:`, body that is not valid (see below), amount not positive, or `from` equals `to` | Fix the request |
| 401 | Wrong or missing token | Fix the token |
| 404 | `from` or `to` account does not exist | Fix the request |
| 409 | Key already used with a different payload | Use a new key |
| 503 | No owner reachable within 10 s, partition without an owner, worker queue full, deadline passed while queued, or 40001 retries exhausted; with `Retry-After` | Retry with the **same** key |
| 500 | Unexpected error, for example a database error that must not be retried | Retry with the **same** key; if it stays, report it |

The two creation endpoints use the same 200, 400, 401 and 409 rules; a standing order with a monthly `firstDate` after day 28 gets 400.

### Error codes and texts (D18)

Every error answer is JSON with one field: `{"error":"<text>"}`, with `Content-Type: application/json`. A client decides by the **status code**; the text is for people and may change. 422 is not in this table: it is a stored result, not an error, and keeps its `{"status":"INSUFFICIENT_FUNDS"}` body.

The checks run from top to bottom and the first one that fails decides the answer.

| Status | When | Error text | Raised by |
| --- | --- | --- | --- |
| 401 | `Authorization` missing, or not exactly `Bearer <token>` | `wrong or missing token` | check in `Api` |
| 400 | `Idempotency-Key` missing or blank | `missing Idempotency-Key header` | check in `Api` |
| 400 | `Idempotency-Key` starts with `sys:` | `keys starting with sys: are reserved` | check in `Api` |
| 400 | Body is not JSON; `from` or `to` missing or not a UUID; `amount` missing, not a whole number, or too large for a `long` | `invalid body: need from and to as UUIDs and amount as a whole number` | `JsonProcessingException` or `IllegalArgumentException` while reading the body |
| 400 | `amount` is zero or negative, or `from` equals `to` | `bad transfer request` | `IllegalArgumentException` from `TransferService` |
| 404 | `from` or `to` account does not exist | `unknown account: <id>` | `UnknownAccountException` |
| 409 | Key already used with a different payload | `key has been used with another payload: <key>` | `KeyConflictException` |
| 503 | Retries exhausted; from plan 2 also no owner, queue full or deadline passed | `temporarily unavailable, retry with the same key` | `RetryExhaustedException` |
| 500 | Anything else | `internal error` | any other `SQLException` or `RuntimeException` |

- 503 also carries `Retry-After: 1` (seconds).
- 500 never shows the real cause to the client, because it may contain SQL. The API writes the full exception to its log, so the error is not swallowed.
- After a 500 or a 503 the client cannot know whether the transfer committed. Repeating the **same** key is safe: the key lookup returns the stored result (section 7).

How a database error reaches the client (retry rules: section 7):

| SQLState | Meaning | Retried by `TxRunner` | Client sees |
| --- | --- | --- | --- |
| `40001` | Serialization conflict or deadlock; nothing written | Yes | Normal result; 503 after 10 attempts |
| `40003` | Commit result unknown | Yes | Normal result, through the key lookup; 503 after 10 attempts |
| `23505` | Same key committed first by another request | Yes | The stored result, or 409 if the payload differs; 503 after 10 attempts |
| `08xxx` | Connection lost or refused | Yes | Normal result; 503 after 10 attempts |
| Any other, for example `42601` (SQL syntax) | A bug, not a passing fault | No | 500 |

NOT\_OWNER (plan 2) stays between the API and the workers; the client never sees it.

### Rules for the account endpoints (D19)

- **Unknown account:** `GET /accounts/{id}/balance` and `GET /accounts/{id}/entries` answer 404 with `unknown account: <id>` when the account does not exist.
- **History check:** the existence check for the history is a strong read; only the entries come from the follower read. A follower read of `accounts` would answer 404 for an account created a few seconds ago.
- **Wrong method:** a known path with a method it does not support, for example `GET /transfers`, answers 405 with `method not allowed` and an `Allow` header naming the supported method. The check runs after the token check (401) and before all others.
- **`limit`:** optional, default 50, allowed 1 to 200. Zero, negative, above 200 or not a whole number answers 400 with `limit must be a whole number from 1 to 200`.
- **Bad id:** an `{id}` in the path that is not a UUID answers 400 with `account id must be a UUID`.
- **Unknown path:** a path under `/accounts` that is not in the endpoint table, for example `/accounts/{id}/something`, answers 404 with `not found`.

## 12. Failure scenarios

Every failure in the model ends in one of two outcomes: the request succeeds exactly once, or it fails visibly and a retry with the same key succeeds exactly once. Each row is a fault-injection test in section 15; rows 1 to 3 are also hit deterministically by failpoints.

| # | Failure | What the system does | Client sees | Invariants at risk, and what protects them |
| --- | --- | --- | --- | --- |
| 1 | Worker crashes before its transaction starts (request queued) | Queued request lost; lease expires; partition reassigned | Timeout, then success on retry | None |
| 2 | Worker crashes after the epoch check, before COMMIT | CockroachDB aborts the uncommitted transaction; nothing written | Timeout, then success on retry | I3: the retry finds no key and applies once |
| 3 | Worker crashes after COMMIT, before replying | Transfer and key are stored | Timeout, then the stored result on retry | I3, I4: key lookup returns the committed result |
| 4 | Worker pauses past its lease, then wakes | If its partitions were already moved, its next transaction reads a newer epoch and aborts, its renewal changes 0 rows, and it exits and is restarted. If its row still exists, its renewal succeeds and it keeps its partitions | NOT\_OWNER handled by the API; success via the new owner | I6: epoch check inside the transaction |
| 5 | Network cut between a worker and the database | Worker holds, cannot renew or commit; same path as a crash | As in 1 to 3 | Same as 1 to 3 |
| 6 | Network cut between the API and a worker that still reaches the database | Worker keeps its lease; its partitions are unreachable from that API | 503 until the link returns; outside the 10 s target | None; availability loss only (limitation, section 16) |
| 7 | Coordinator primary crashes or pauses | Workers keep serving; standby takes the leader lease within about 5.5 s | Nothing, unless a worker fails at the same time | Two leaders: prevented by the leader epoch check |
| 8 | Both coordinators down | Live workers keep serving; a dead worker's partitions stay with their dead owner | 503 for those partitions only | None; availability loss only |
| 9 | One CockroachDB node down | Ranges led from that node stall until new leaseholders take over; if the `workers` range stalls, every worker holds, then renews once the range recovers; the grace rule keeps the coordinator from expiring them | Slower responses or 503 for some seconds (E1 measures how long) | None if the renewal and grace rules work (section 6); E1 tests them |
| 10 | Two CockroachDB nodes down | Cluster has no majority and refuses writes | 503 for everything | None; the system stops instead of answering wrongly (N5) |
| 11 | Serialization conflict (hot source or hot destination) | Worker retries with backoff, up to 10 attempts | Higher latency; 503 if retries run out | None |
| 12 | Commit result unknown (40003) | Worker retries; key lookup resolves it | Correct result | I3, I4 |
| 13 | Client retries the same request | Key lookup returns the stored result | Same response as the first time | I3 |
| 14 | Client reuses a key with a different payload, or sends a `sys:` key | Nothing applied | 409 or 400 | I3, I7 |
| 15 | Partition moved while a request is in flight (rebalance) | Old owner gets epoch mismatch; API forwards to new owner | Success, slightly slower | I6 |
| 16 | API attempt times out on a slow but live worker | API retries; the retry attaches to the request already queued | Success; one transfer | I3: key lookup |
| 17 | Owner dies while running a standing order | Uncommitted run aborted; new owner selects it again and runs it once | Nothing | I7: `scheduled_runs` primary key |
| 18 | Outage across midnight, or several missed periods | New owner runs each missed occurrence once, oldest first | Nothing | I7 |
| 19 | An API instance crashes or pauses | Its in-flight requests may be queued or committed at a worker; the client retries on the other instance | Connection reset or 12 s timeout, then success | I3: the retry attaches to the queued entry or finds the stored result |
| 20 | Planned worker shutdown (deploy) | Worker drains; the coordinator moves its partitions as planned moves; the worker exits once it owns nothing | Short handover gaps (to be measured), no lease wait | I6: every move raises the epoch |

## 13. Design decisions

Nineteen decisions shape the system; each lists the options considered and what the choice gives up, as material for the thesis chapter on design alternatives.

| # | Decision | Choice | Alternatives considered | Why | What we give up |
| --- | --- | --- | --- | --- | --- |
| D1 | Overall approach | A: own coordinator, correctness proven in depth | B: A plus own Raft; C: etcd, Kafka, Kubernetes | Depth and testing beat breadth; every part is defensible | No own consensus in core scope (Raft is a stretch) |
| D2 | Database | CockroachDB, 3 nodes | PostgreSQL with standby, sharding and sagas | Built-in replication and serializable distributed transactions | Less own work on database failover; retry handling and commit latency |
| D3 | Where state lives | Stateless workers, all durable state in the database | In-memory state plus replicated log; event sourcing | Moving work means moving a right to act, not data | One database round trip per operation |
| D4 | Splitting the work | 64 fixed hash partitions, one owner each | No owners, any worker runs any transfer, `SKIP LOCKED` for standing orders; range partitioning; one owner per account | Per-account order and batching; one fenced home for per-partition logic | Slower failover than no owners (H3); a hot account loads one worker; partition count fixed |
| D5 | Failure detection | Leases stored in the database, renewed by workers, expired by the coordinator using database time | Heartbeats to coordinator memory; etcd or ZooKeeper; Kubernetes restarts | One time source; coordinator holds no state; workers survive coordinator loss | Detection takes at least the TTL; a database stall can look like dead workers (section 6) |
| D6 | Fencing stale owners | Epoch per partition, checked inside every transaction | Trust lease timing only; lock the partition row with `SELECT FOR UPDATE` | Safe under any pause or clock error; one cheap read | One extra read per transfer; reassignment can conflict with in-flight transfers |
| D7 | Cross-partition transfers | Source owner runs one transaction, checks only the source epoch | Saga across owners; two-phase commit by hand; check both epochs | Debits are what need a single decider; credits commute | No help for hot destinations |
| D8 | Transfer correctness | One serializable transaction, double-entry ledger | Saga with compensations; outbox; balance-only updates | Atomic and auditable; nothing to compensate | Throughput limited by contention on hot accounts |
| D9 | Duplicates | Idempotency key stored in the same transaction, kept forever; `sys:` keys reserved | Deduplication window; naturally idempotent operations | Exact at-most-once with no time limit | Storage grows with every transfer |
| D10 | Read consistency | Strong for writes and balances; follower reads for history | Strong everywhere; eventual everywhere | Balances must be exact; history can lag seconds | History may miss the latest transfers briefly |
| D11 | Coordinator availability | Primary and standby, fenced leader lease in the database | Single coordinator; Raft-replicated coordinator | Simple and fenced; the database already provides consensus | Coordinator depends on database availability (as does everything else) |
| D12 | Contention inside an owner | One queue per source account, optional batching | No queue (each request its own transaction); one queue per partition | Removes self-inflicted conflicts on a hot source; batching cuts commits | Queued requests are lost on a crash; queues need bounds |
| D13 | Checking I6 | Ownership history plus commit timestamps read through a changefeed | Per-partition sequence counter in every transfer; `crdb_internal_mvcc_timestamp` column; `now()` timestamps | Tied to real commit order with no shared hot row. The changefeed updated option is documented; crdb\_internal\_mvcc\_timestamp was not found in the official documentation, and Cockroach Labs describes crdb\_internal objects as unstable and subject to change without notice | Depends on changefeed timestamps meaning commit time (to confirm in a spike) |
| D14 | Standing orders exactly once | `scheduled_runs` row with primary key (order, due date) in the run's transaction | Idempotency key only; `SKIP LOCKED` claims without owners | Exactly-once enforced by the schema and checkable (I7) | One more table and write per run |
| D15 | Planned shutdown | Worker sets a draining flag; the coordinator moves its partitions | Kill and let the lease expire; the worker releases its own partitions | No lease wait on deploys; only the coordinator ever writes ownership, so every change is fenced and recorded the same way | Needs a live coordinator; without one, shutdown falls back to lease expiry |
| D16 | Idempotent account creation | `create_key` column, `NOT NULL UNIQUE`; `create(createKey, allowNegative)` returns the existing id for a known key with the same payload (409 for another payload), otherwise generates the id (section 11) | Caller supplies the account id (`create(UUID id, ...)`); use the account id itself as the key | A retried `POST /accounts` after a lost response cannot create a second account; callers never invent ids | One more unique index; a same-key race ends in 23505 and needs the retry of section 7 |
| D17 | Lock order for balances | A transfer updates its two balance rows in ascending account id order, whatever the direction of the money | Source first, then destination; `SELECT ... FOR UPDATE` on both rows in id order; rely on the database to break deadlocks | Opposite transfers (A to B and B to A) take the same locks in the same order, so they cannot deadlock on the balances | Every code path that updates several balances must keep the order; plain serialization conflicts remain and still need the retry of section 7 |
| D18 | Error answers | JSON body `{"error":"<text>"}` on every error; an unexpected error answers 500 `internal error` and is logged in full (section 11) | Empty error bodies; drop the connection on an unexpected error | Clients and a later web app can show a reason; a 500 is told apart from a network fault, and SQL details stay in the log | A bit more code and tests; the texts must be kept in step with the code |
| D19 | Account endpoint rules | 404 for reads of an unknown account and for an unknown path under `/accounts`; 400 for an id that is not a UUID; 405 for a wrong method; history `limit` default 50, maximum 200, otherwise 400 (section 11) | Empty history for an unknown account; lower a too large `limit` silently; no maximum | A wrong id is told apart from an empty history; one request cannot read an unbounded history | The history needs a second, strong read to check the account |

Rejected alternatives worth defending out loud: **no owners with `SKIP LOCKED`** (simpler and probably faster to fail over; kept as the measured baseline rather than dismissed) and **sagas for transfers** (needed only when the two accounts live in different databases, which is not the case here).

## 14. Deployment

The test bed runs on one machine with Docker Compose: every process is its own container, and a proxy on each network path lets tests cut or slow links on demand.

```mermaid
flowchart TB
    subgraph Host["One machine, Docker Compose"]
        LG["Load generator<br/>+ client history log"]
        IC["Invariant checker<br/>(runs after each test)"]
        FI["Fault injector<br/>docker kill / pause / stop, proxy API"]

        subgraph AP["API"]
            A1["api-1"]
            A2["api-2"]
        end
        subgraph WK["Workers"]
            W1["worker-1"]
            W2["worker-2"]
            W3["worker-3"]
        end
        subgraph CO["Coordinators"]
            C1["coordinator-a"]
            C2["coordinator-b"]
        end
        TP{{"Toxiproxy<br/>one proxy per link"}}
        subgraph CR["CockroachDB"]
            D1[("crdb-1")]
            D2[("crdb-2")]
            D3[("crdb-3")]
        end
    end

    LG --> AP
    AP --> TP
    TP --> WK
    WK --> TP
    CO --> TP
    TP --> CR
    IC --> CR
    FI -.->|"kill, pause, stop"| AP
    FI -.->|"kill, pause, stop"| WK
    FI -.->|"kill, pause, stop"| CO
    FI -.->|"kill"| CR
    FI -.->|"cut, delay links"| TP
```

| Fault | Tool | How |
| --- | --- | --- |
| Crash at a random moment | Docker | `docker kill <container>` |
| Crash at an exact point in a transfer | Failpoints in the worker code | Test configuration names a point (before BEGIN, after the epoch check, before COMMIT, after COMMIT before the reply) and an action (exit, or pause for N seconds); off in normal builds |
| Long pause (like garbage collection) | Docker | `docker pause`, wait, `docker unpause` |
| Network cut or delay on one link | Toxiproxy | Disable a proxy, or add a latency toxic |
| Database node loss | Docker | Kill one `crdb` container |
| Planned shutdown (deploy) | Docker | docker stop sends SIGTERM, then kills the container after the stop grace period (set to 30 s) |

Every container has a Docker Compose restart policy, so a worker that exits after losing its lease comes back with a new `worker_id`. The test bed needs outbound internet access, because the CockroachDB license requires telemetry (section 16). On one machine the numbers show relative behavior (failover time, effect of contention), not production capacity.

## 15. Evaluation method

The system passes if every fault-injection run ends with zero invariant violations, every measured failover stays under 10 s, and deliberately broken builds are caught by the checker; throughput, latency and the comparison with a no-owner baseline are reported, not set as targets.

### Experiment E1: database node loss and lease renewals (early)

Run before building the coordinator (build step 1). Three workers renew leases every 1 s against the 3-node cluster. Kill the node that holds the lease of the `workers` table's range, repeat 20 times, and record the longest gap between successful renewals of any worker. The result sets the TTL and the grace period G of section 6, and shows whether workers survive the stall with the renewal and grace rules in place. Until then the 5 s TTL is provisional.

### Experiment E2: a paused transaction and the epoch change

With fencing on, pause a worker at the failpoint after its epoch check, let the coordinator move its partition, then resume it; 20 runs. Record whether the transfer commits and how its commit timestamp compares with the ownership change. Expected, to be confirmed: it either aborts or commits with a timestamp below the change, never above it. The result confirms the statement in section 6 that fencing guarantees serialization order, not wall-clock order.

### Systems compared

| System | Description |
| --- | --- |
| Owner + queue (core) | The design as written, batching off; the source row is read without `FOR UPDATE`, because the queue already serializes each account |
| Owner + queue + batching (optional) | Batching on, up to 16 transfers per transaction; reported if time allows, outside the core success criteria |
| No-owner baseline | Same API and schema; any worker runs any transfer; the transaction locks the source row with `SELECT ... FOR UPDATE`, so transfers from one account wait in the database instead of retrying; standing orders claimed with `SELECT ... FOR UPDATE SKIP LOCKED`; no coordinator, leases or epochs. Routing: the API sends each request to the next worker in its configured list (round robin) and, on a 2 s attempt timeout or connection failure, retries the next worker with the same key |

### Workloads

- 100,000 accounts, each funded at setup from one system account that may go negative.
- **Uniform:** random source and destination pairs, random amounts; most transfers cross partitions.
- **Hot source:** a Zipf distribution over source accounts, so a few accounts send most transfers (tests H1).
- **Hot destination:** a Zipf distribution over destination accounts (tests H2).
- **Standing orders:** 10,000 daily orders; the test picks the time zone of the day calculation so that midnight falls during a fault.
- Clients retry on timeout and 503 with the same key, as a real client would. The load generator logs every request: key, payload, and outcome (APPLIED, rejected, or unknown).

### Fault scenarios

- **Deterministic:** each failpoint of section 14 (crash or 15 s pause before BEGIN, after the epoch check, before COMMIT, after COMMIT before the reply), 20 runs each.
- **Random:** the scenarios of section 12, each run for 5 minutes under load with the fault at a random moment, 20 runs each; kill-a-worker runs 100 times, because it produces the main failover numbers. A combined run injects random faults for 30 minutes.
- Failover numbers are reported as maximum and full distribution per system. With 100 samples the claim is "every run under 10 s", not a p99.

### Invariant checker

After every run, a separate program reads the database and the client log and checks I1 to I7 (section 3). It reports every violation with the keys involved; a run with any violation fails.

**Checking I6 with commit timestamps.** `now()` gives a transaction's start time, not its commit order, so the checker uses commit timestamps instead. Before each run it opens a changefeed on `transfers` and `ownership_history` with the `updated` option, read over JDBC, and after the run waits for a resolved timestamp past the end of the run. For a transfer with source partition `p`, epoch `e` and timestamp `t`, it requires `history(p, e) < t < history(p, e + 1)`. A spike before build step 3 confirms that `updated` carries the commit timestamp; if not, the fallback is a per-partition sequence counter (D13).

**Why the check is sound.** A transfer that read epoch `e` and committed after the change to `e + 1` would have been ordered after that change, so it would have read `e + 1`. A committed transfer with epoch `e` therefore has a timestamp below the change. A stale write that skipped the epoch check fails the comparison even if no newer transfer exists.

### Negative tests: the checker can fail

| Broken build | Injected with | Checker must report |
| --- | --- | --- |
| Fencing check switched off | Pause at the failpoint before BEGIN until the partition has moved, then let it run (a fresh transaction, so it commits after the change) | I6 violation |
| Worker replies APPLIED before COMMIT | Failpoint crash before COMMIT | I4 violation |
| `scheduled_runs` insert skipped | Crash the owner during a standing-order run | I7 violation |
| One ledger entry dropped | Normal load | I1 and I2 violations |

Each broken build runs until the checker reports the violation; a broken build the checker passes is a bug in the checker.

### Measurements

| Metric | Definition | Compared across |
| --- | --- | --- |
| Failover time | From the kill until every request that was in flight at the killed worker has succeeded on retry; the same definition for all systems. Owner systems also report the first successful transfer per affected partition (N2) | The systems at the chosen TTL; owner systems also at TTL 2, 5 and 10 s as a sensitivity study, with renewal interval and margin at TTL / 5 |
| Throughput | Applied transfers per second | The systems; uniform, hot-source and hot-destination workloads; 1 to 6 workers |
| Latency | p50, p95, p99 of `POST /transfers` | Normal operation vs during each fault |
| Retry rate | Serialization retries per applied transfer | The systems, per workload |
| Lost work | Requests that ended in 503 during failover | Each scenario |
| E1 stall | Longest gap between successful renewals after a database node dies | 20 kills |
| E2 outcome | Abort, or commit below or above the ownership change | 20 runs |
| Planned handover gap | Per moved partition, from the epoch change until its first successful transfer on the new owner, during rebalancing and drains | Owner systems; rolling restart of all three workers |

### Success criteria

- [ ] Zero invariant violations across all runs
- [ ] Every negative test caught by the checker
- [ ] Every measured failover under 10 s at the TTL chosen after E1 (sensitivity runs at other TTLs are reported, not judged)
- [ ] Every due standing-order occurrence processed exactly once across failures
- [ ] H1, H2 and H3 each confirmed or rejected with data, and reported either way (H1b and batching are optional)

## 16. Risks, limitations, related work and build order

The main risks are time and two unknowns about CockroachDB (stall length and changefeed timestamps), so the build order settles both with small experiments before the coordinator is built.

### Risks

| Risk | Effect | Mitigation |
| --- | --- | --- |
| E1 shows renewal stalls too long for a TTL that keeps failover under 10 s | Failover target missed, or every worker expires on a database node loss | Set G from the E1 data (section 6), which protects workers without lengthening the TTL; if the TTL must still grow, revise the 10 s target with the E1 data as evidence |
| Changefeed `updated` timestamps are not commit timestamps | I6 cannot be checked as designed | Spike before step 3; fallback is a per-partition sequence counter (D13), with its contention cost measured |
| Ownership shows no benefit (H1 rejected) | Weaker case for the coordinator | Report it; the thesis then argues from the measured trade-off, not from a claim |
| Fault-injection work takes longer than planned | Fewer scenarios tested | Failpoints and invariant checker early (step 3); drop the stretch goal first |
| CockroachDB license | The Enterprise Free license covers non-commercial academic research, is renewed yearly, and requires telemetry; clusters are throttled after 7 days without it | Keep the test bed online; renew before the license year ends; confirmed on the official licensing FAQ |
| Mermaid diagrams render differently in the thesis template | Formatting work late | Export SVG from the Mermaid sources early |

### Limitations

- One machine: measured numbers show relative behavior, not production capacity.
- Gray failure (scenario 6): a worker that reaches the database but not the API keeps its partitions, so they stay unavailable until the link returns. Failure detection here sees only the worker-to-database path; detecting what the API sees would need reports from requesters, which is future work.
- A failed worker's partitions are unavailable for several seconds; correctness is kept by giving up availability during failover.
- Requests queued in a worker are lost when it crashes; clients recover them by retrying with the same key.
- Idempotency records are kept forever; a real system would archive them.
- One currency, no fees, minimal authentication; monthly standing orders limited to days 1 to 28.

### Related work

- **Ledgers and idempotency:** Stripe's Ledger article and idempotency article; Modern Treasury's How to Scale a Ledger series. Source of the double-entry design and the key-in-the-same-transaction pattern.
- **Leases and fencing:** Kleppmann and Riccomini, *Designing Data-Intensive Applications*, 2nd ed.; Joshi, *Patterns of Distributed Systems* (lease, generation clock). The epoch is a generation clock.
- **Distributed transactions:** Spanner (Corbett et al.), CockroachDB: The Definitive Guide, DynamoDB transactions (Idziorek et al., ATC 2023), FoundationDB (Zhou et al., SIGMOD 2021). Background for choosing one serializable transaction over sagas.
- **Consensus:** Raft (Ongaro and Ousterhout, ATC 2014). Used inside CockroachDB; own implementation is the stretch goal.
- **Gray failure:** Huang et al., Gray Failure: The Achilles' Heel of Cloud-Scale Systems (HotOS 2017), which names differential observability; Huang et al., Capturing and Enhancing In Situ System Observability for Failure Detection (Panorama, OSDI 2018), which detects failures from what requesters see. Background for scenario 6.
- **Testing:** Jepsen analyses; Huang et al., Metastable Failures in the Wild (OSDI 2022), relevant to retry storms.

The bibliography document marks which references are still to be verified before they enter the thesis.

### Build order

1. Single worker, CockroachDB, ledger, idempotency, retry handling (implementation plan 1); experiment E1
2. Coordinator, worker leases, partitions, epoch fencing, ownership history, per-account queues, migration, standing orders, cold start and graceful shutdown
3. Changefeed timestamp spike; experiment E2; failpoints; invariant checker with negative tests; fault injection
4. Coordinator standby; second API instance and client failover; 3-node database failure tests
5. No-owner baseline; batching (optional); benchmarks and contention analysis (H1 to H3)
6. Stretch: own Raft

### Open questions

- Scenario 6: keep it as a limitation (current text), or detect it from the API side.
- TTL and grace period G (section 6), after E1.
- Foreign keys: the diagram in section 10 marks FK links, but no text says whether they are declared constraints. `accounts.partition_id` cannot reference `partitions` before plan 2 creates that table.

## 17. Change log

Every change to the approved design is listed here, newest first, with the decision note that records it.

| Date | Change | Sections | Record |
| --- | --- | --- | --- |
| Dec 23, 2026 | Added D19: 404 for reads of an unknown account and for an unknown path under `/accounts`, 400 for an id that is not a UUID, 405 for a wrong method, history `limit` default 50 and maximum 200. New part "Rules for the account endpoints" in section 11; two open questions closed. | 11, 13, 16 | `docs/decisions/0004-account-endpoint-rules.md` |
| Dec 23, 2026 | Added D18: every error answer carries `{"error":"<text>"}`, and an unexpected error answers 500. New part "Error codes and texts" in section 11; its 400 row now also names an invalid body. One open question added (wrong HTTP method). | 11, 13, 16 | `docs/decisions/0003-json-error-body.md` |
| Dec 23, 2026 | Added D17: the two balance updates of a transfer run in ascending account id order. The design gave no order; source-first order deadlocked opposite transfers in the Task 3 concurrency test. | 7, 13 | `docs/decisions/0002-lock-order.md` |
| Dec 19, 2026 | Clarified D16 and "Account creation": a known `create_key` with a different `allowNegative` is a key conflict (409). This only spells out the existing 409 rule of section 11 for creation endpoints; no behavior changed. | 11, 13 | This entry |
| Dec 19, 2026 | Parts 1 and 2 merged into this one document; it becomes the single source of truth. Folded in: `create_key` on `accounts` and `create(createKey, allowNegative)` returning the id (D16); `partition_id = Math.floorMod(id.hashCode(), 64)`; `created_at` and the `entries (account_id, created_at)` index built in plan 1; 23505 retry also covers `create_key`. Two open questions added. | 5, 7, 10, 11, 13, 16 | `docs/decisions/0001-idempotent-account-creation.md` |
