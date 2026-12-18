> Part 1 of 2 (sections 1 to 8). Part 2: `docs/design-fault-tolerant-ledger-part2.md`. Live version: https://claude.ai/artifact/BXKMRv7bnCPMjx6CQAZyXj

# Design: Fault-tolerant accounts and transactions

Dec 7, 2026 · @Tudor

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

1. At creation, an account gets `partition_id = hash(account_id) mod 64`, stored in the `accounts` row. It never changes.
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
                W->>DB: update 2 balances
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
| SQLState 23505 on the transfers key | Another request with the same key committed first | Retry; the key lookup returns its result |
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
