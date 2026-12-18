# Design: Fault-tolerant accounts and transactions (part 2 of 2)

> Sections 9 to 16. Part 1: `docs/design-fault-tolerant-ledger.md`. Live version: https://claude.ai/artifact/BXKMRv7bnCPMjx6CQAZyXj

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
| `accounts` | `balance` is kept in the row for fast checks and must always equal the sum of the account's entries (I2). `create_key` holds the idempotency key of `POST /accounts`. Index on `partition_id`. |
| `transfers` | One row per idempotency key, including rejected transfers. `status` is APPLIED or INSUFFICIENT\_FUNDS. Client keys never start with `sys:`; system keys always do. `worker_id` and `epoch` record who wrote it, for checking I6. Kept forever; it is the audit trail. `created_at` is informational only: it is the transaction's start time, not its commit order. |
| `entries` | Append-only. An applied transfer has exactly two rows, `-amount` and `+amount`. Index on `(account_id, created_at)` for history reads. |
| `standing_orders` | `create_key` holds the idempotency key of `POST /standing-orders`. `next_run_date` advances in the same transaction as each run. Index on `next_run_date`. |
| `scheduled_runs` | Primary key (order\_id, due\_date): an occurrence can be recorded only once (I7). `status` is APPLIED or INSUFFICIENT\_FUNDS. |
| `partitions` | 64 rows created at setup with epoch 0 and no owner (section 8, cold start). `owner_worker` is null while a partition waits for an owner. |
| `ownership_history` | One row per ownership change, written in the same transaction as the epoch change; the owner is empty when no live worker could take the partition. Its commit timestamp marks when that epoch began (I6). |
| `workers` | One row per running worker process; the coordinator deletes the row when its lease expires, and a draining worker deletes its own row once it owns nothing. The draining flag is set on shutdown (section 8). |
| `coordinator_leader` | Exactly one row. |

Implementation plan 1 already defines `accounts`, `transfers` and `entries`; it needs `create_key` on `accounts`. Plan 2 adds `worker_id` and `epoch` to `transfers`, the four control tables and the two standing-order tables.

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

### Responses for `POST /transfers`

| HTTP status | Body or meaning | Client should |
| --- | --- | --- |
| 200 | `{"status":"APPLIED"}` | Done |
| 422 | `{"status":"INSUFFICIENT_FUNDS"}` | Done; repeating the key returns the same answer |
| 400 | Missing key, key starting with `sys:`, amount not positive, or `from` equals `to` | Fix the request |
| 401 | Wrong or missing token | Fix the token |
| 404 | `from` or `to` account does not exist | Fix the request |
| 409 | Key already used with a different payload | Use a new key |
| 503 | No owner reachable within 10 s, partition without an owner, worker queue full, deadline passed while queued, or 40001 retries exhausted; with `Retry-After` | Retry with the **same** key |

The two creation endpoints use the same 200, 400, 401 and 409 rules; a standing order with a monthly `firstDate` after day 28 gets 400.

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

Fifteen decisions shape the system; each lists the options considered and what the choice gives up, as material for the thesis chapter on design alternatives.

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
