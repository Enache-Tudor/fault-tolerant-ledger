# Build roadmap: fault-tolerant ledger (no deadline)

Goal: implement the design in `design-fault-tolerant-ledger.md` (sections 1 to 8) and `design-fault-tolerant-ledger-part2.md` (sections 9 to 16) the way a real team would: small steps, tests first, always a working system. Phases follow the build order in design section 16, and phase numbers match plan numbers (Phase 2 = plan 2, and so on). Move on only when the phase's exit check passes, not by date. Each phase lists the design sections it implements; the coverage table at the end maps every mechanism to its phase.

| Phase | Builds | Design build step | Status |
| --- | --- | --- | --- |
| 0 | Workshop setup | before step 1 | Done |
| 1 | Core ledger on one worker, then E1 | 1 | Next |
| 2 | Coordinator, leases, fencing, routing, queues, standing orders, drain | 2 | |
| 3 | Proof tools: changefeed spike, failpoints, checker, test bed, E2, fault scenarios | 3 | |
| 4 | Redundancy: coordinator standby, second API, 3-node database failures | 4 | |
| 5 | Baseline, benchmarks, hypotheses H1 to H3 | 5 | |
| 6 | Stretch: own Raft | 6 | |

## Phase 0: Workshop setup (done)
- JDK 25, Maven, Docker, git. `pom.xml` with groupId `ro.ase`, artifactId `ledger`, JUnit 5. Package `ro.ase.ledger`.
- GitHub Actions runs `mvn -B verify` on every push and pull request (`.github/workflows/ci.yml`).
- `SmokeTest` passes. `docs/decisions/README.md` explains the decision-note format.
- **Exit check (passed):** the smoke test passes in CI.

## Phase 1: Core ledger on one worker (plan 1), then E1
Design: sections 7 (transfer flow, errors and retries), 10 (`accounts`, `transfers`, `entries`), 11 (responses), 15 (E1).

Failures this phase handles: client retries (idempotency key), serialization conflicts (40001 retry), unknown commit results (40003 retry plus key lookup), duplicate concurrent requests (23505 retry).

### 1.1 Plan 1, tasks 1 to 4
- Task 1 schema and accounts, Task 2 idempotent transfer, Task 3 retries and unknown commits, Task 4 HTTP API.
- Test first, one commit per task. Spend the most care on Task 3: its concurrency tests are the base of every later phase.
- Pin the CockroachDB image in `DbTest`. Testcontainers, the PostgreSQL JDBC driver and Jackson are new dependencies: say why in the commit that adds each.

### 1.2 Gaps between plan 1 and the design (decide before starting the affected task)
Plan 1 was written before the design was finished. These differences must be settled, not fixed silently (CLAUDE.md: if code and design disagree, stop and ask):

| Gap | Design says | Plan 1 has | Affects |
| --- | --- | --- | --- |
| `accounts.create_key` | Section 10: "plan 1 needs `create_key` on `accounts`"; F1 creation is idempotent | No `create_key`; `Accounts.create(UUID id, ...)` takes the id from the caller | Task 1 |
| `accounts.partition_id` | Section 5: `hash(account_id) mod 64`, set at creation, never changes; index on it | Not in the schema | Task 1 (cheaper now than an `ALTER` with data in plan 2) |
| `created_at` columns | `accounts`, `transfers`, `entries` have `created_at`; index `entries(account_id, created_at)` for history | Not in the schema | Task 1 |
| Unknown account | UNKNOWN_ACCOUNT, rolled back, not stored under the key; API answers 404 | Not covered; `Status` has only APPLIED and INSUFFICIENT_FUNDS | Task 2, Task 4 |
| Retries exhausted | 40001 on the 10th attempt gives RETRY_EXHAUSTED; API answers 503 with `Retry-After` | `TxRunner` has a max of 10 but no defined outcome or test | Task 3, Task 4 |
| `sys:` keys | API rejects client keys starting with `sys:` with 400 | Not covered | Task 4 |
| Other endpoints | Six endpoints (section 11): `POST /accounts`, `GET /accounts/{id}/balance`, `GET /accounts/{id}/entries` (follower read) work without an owner | Only `POST /transfers` | Suggest a Task 5 in plan 1 for the three account endpoints; standing-order endpoints wait for Phase 2 |

### 1.3 Experiment E1: database node loss and lease renewals
- Run before building the coordinator (design section 15): the result sets the worker lease TTL and the grace period G, which Phase 2 depends on.
- Needs: a 3-node CockroachDB cluster in Docker Compose (first piece of the test bed, section 14), the `workers` table, and a minimal renewal loop (3 renewers, every 1 s, `UPDATE workers SET lease_expires_at = now() + TTL`). Build these as throwaway-quality but tested code; the real worker lease comes in 2.2.
- Kill the node holding the leaseholder of the `workers` range, 20 times; record the longest gap between successful renewals of any renewer. Keep raw results and the script in the repo.
- Write a decision note with the chosen TTL and G (open question in section 16). If the stall forces a TTL that breaks the 7.6 s failover budget (section 8), raise it with your supervisor before Phase 2, using the E1 data.

**Exit check:**
- Every case in plan 1's "Review Focus" plus the gaps in 1.2 that you accepted has a passing test.
- Concurrency tests (`sameKeyConcurrently`, `oppositeDirections`) pass 50 runs in a row.
- E1 result recorded; TTL and G fixed in a decision note.

## Phase 2: Coordinator, leases, fencing (plan 2)
Design: sections 5, 6, 7 (standing orders), 8, 10 (control and standing-order tables), 11.

This is the largest phase. Write plan 2 first in plan 1's format; consider splitting it into plan 2a (2.1 to 2.5: ownership works end to end) and plan 2b (2.6 to 2.9: queues, moves, standing orders, drain). Each step below has its own exit check so the system stays working between steps.

Failures this phase handles: worker crash, worker pause past its lease, worker losing its database link (lease expiry and reassignment); stale owner writing after it lost a partition (epoch fencing); database stall that outlasts the TTL (renewal-while-row-exists plus the grace rule); coordinator crash halfway through a reassignment (one transaction per dead worker).

### 2.1 Control tables and cold start
- Tables `workers`, `partitions`, `ownership_history`, `coordinator_leader`; add `worker_id` and `epoch` to `transfers` (section 10).
- Setup creates 64 `partitions` rows, `owner_worker = NULL`, epoch 0, no history rows; one `coordinator_leader` row (section 8, cold start).
- **Exit:** migration test shows 64 unowned partitions at epoch 0 and one leader row.

### 2.2 Worker lease, hold and exit
- Register with a fresh `worker_id` per process start; renew every TTL / 5; the row's existence, not its expiry, is the right to renew (section 6).
- Local deadline on a monotonic clock (last successful renewal + TTL - TTL / 5); after it, **Holding**: no new transactions, keep renewing; a later renewal ends the hold.
- Renewal that changes 0 rows: drop all partitions and exit.
- Ownership poll every 1 s: `SELECT partition_id, epoch FROM partitions WHERE owner_worker = $me`.
- **Exit:** tests for each lifecycle transition in the section 6 state diagram (Registered, Owning, Holding, Fenced, Stopped), using a controllable clock for the deadline.

### 2.3 Coordinator: expiry, grace rule, reassignment, rebalancing
- Check every 0.5 s. `healthy_since` on a monotonic clock, reset by any gap over 1 s and on becoming leader; expire workers only when `healthy_since` is at least G old.
- One transaction per dead worker: check leader holder and epoch; `DELETE ... WHERE lease_expires_at < now()` (0 rows: roll back); per partition raise epoch, set owner, insert history row.
- Assignment: least-loaded live worker; if none, raise the epoch with `owner_worker = NULL` and a history row with no owner. Each check also assigns unowned partitions (cold start step 3) and moves one partition if the most-loaded worker has two or more than the least-loaded (F7).
- Only the coordinator writes `partitions`. Single coordinator here; the standby comes in Phase 4, but the leader-epoch check is in every transaction from day one.
- **Exit:** tests for: renewal racing the delete (one wins); a coordinator gap delays expiry by G; a dead worker's partitions move in one transaction with history rows; rebalancing converges with one move per check.

### 2.4 Epoch fencing inside the transfer
- Every transfer transaction first reads the source partition's epoch and aborts with NOT_OWNER if it differs from the held epoch (section 6). Record `worker_id` and `epoch` on each transfer.
- Destination epoch is not checked (section 5, D7).
- **Exit:** a test that raises the epoch between the worker's poll and its transfer gets NOT_OWNER and writes nothing; a transfer into a partition that is changing owner still succeeds.

### 2.5 API routing to owners
- API caches the partition-to-owner map; refresh every 1 s and after every failed attempt. Forward each transfer to the owner of the source partition with a 2 s attempt timeout.
- Retry NOT_OWNER, timeouts and connection failures for up to 10 s, sending the time left with each attempt; then 503 with `Retry-After`. NULL owner: 503 at once.
- Reads and creations stay direct to the database (section 11).
- **Exit (end of plan 2a):** with 3 workers and 1 coordinator running locally, kill a worker mid-transfer; another worker takes over its partitions; the retry with the same key succeeds once; total money unchanged.

### 2.6 Per-account queues
- One FIFO queue per source account, at most one transaction per account at a time; plain `SELECT` on the source row, not `FOR UPDATE` (section 5).
- Retries attach to a queued entry with the same key and payload; other payload: 409 at once.
- Deadline per entry (dropped with 503 if it passes before the transaction starts; a running transaction is never cut off). Total bound of 1,000 entries per worker; full: 503.
- On a newer epoch or a partition missing from the poll: NOT_OWNER to every queued entry of that partition.
- Batching stays off and unbuilt here; it is optional and lives in Phase 5.
- **Exit:** tests for attach, 409 on different payload, deadline drop, queue full, and NOT_OWNER flush; concurrency tests pass 50 runs in a row.

### 2.7 Planned partition moves
- Rebalancing moves use the reassignment statements without the `DELETE`.
- A worker receiving a request for a partition it does not hold re-reads that partition's row once before answering NOT_OWNER (section 8).
- **Exit:** under load, a rebalance moves a partition; no request fails; total money unchanged.

### 2.8 Standing orders (F5)
- Tables `standing_orders` (with `create_key`) and `scheduled_runs` (PK `order_id, due_date`).
- `POST /standing-orders` and `GET /standing-orders/{id}`; monthly `firstDate` after day 28 gets 400.
- "Today" from database time in a configurable zone (Europe/Bucharest by default). Owner selects `next_run_date <= today` every 1 s, oldest first; runs wait in the source account's queue, never batched.
- One transaction per occurrence: epoch check, `scheduled_runs` insert, transfer under `sys:<order_id>:<due_date>` (or INSUFFICIENT_FUNDS), advance `next_run_date`.
- **Exit:** tests for catch-up of several missed periods, an outage across midnight (by moving the zone), insufficient funds advancing the order, and a duplicate run rejected by the primary key.

### 2.9 Graceful shutdown (D15)
- SIGTERM: worker sets `draining = true` and keeps serving; coordinator moves its partitions as planned moves; the worker exits 0 once it owns nothing, deleting its own row. No other live worker: partitions become unowned.
- **Exit:** stop a worker under load; no request lost; no lease wait (handover gap well under the TTL).

**Phase 2 exit check:** kill a worker mid-transfer (2.5), rebalance under load (2.7), drain a worker (2.9) and kill the owner during a standing-order run; in each case another worker takes over, no transfer or run is applied twice, total money unchanged. Decision notes D3 to D9, D12, D14, D15 written.

## Phase 3: Proof tools (plan 3)
Design: sections 12, 14, 15 (E2, invariant checker, negative tests, fault scenarios), D13.

Failures this phase handles: none new. It proves that the mechanisms of Phases 1 and 2 handle the failures of section 12, and that the checker would notice if they did not.

1. **Changefeed spike, first.** Confirm that a changefeed with the `updated` option on `transfers` and `ownership_history`, read over JDBC, carries commit timestamps. If not, switch to the per-partition sequence counter (D13 fallback) and measure its contention. Write the decision note.
2. **Failpoints** in the worker: before BEGIN, after the epoch check, before COMMIT, after COMMIT before the reply; action exit or pause N s; off in normal builds.
3. **Full test bed** in Docker Compose (section 14): 3 CockroachDB nodes, 3 workers, coordinator, API, restart policies, stop grace period 30 s, Toxiproxy on each link, a fault injector (`docker kill/pause/stop`, proxy API). Toxiproxy is a new tool: note why.
4. **Load generator** with the client history log (key, payload, outcome APPLIED, rejected or unknown); clients retry with the same key on timeout and 503.
5. **Invariant checker** for I1 to I7, run after every test; reports every violation with its keys.
6. **Negative tests** (section 15): fencing switched off gives I6; APPLIED before COMMIT gives I4; `scheduled_runs` insert skipped gives I7; one entry dropped gives I1 and I2.
7. **Experiment E2:** pause at the failpoint after the epoch check, move the partition, resume; 20 runs; record abort or commit and the timestamp against the ownership change.
8. **Fault scenarios** of section 12 that need only one coordinator, one API and a healthy database (rows 1 to 5, 11 to 18, 20): deterministic failpoint runs (20 each) and random runs (5 minutes under load, 20 each; kill-a-worker 100 times).

**Exit check:** every scenario above ends with zero invariant violations; every broken build is caught; E2 result recorded; every kill-a-worker run fails over in under 10 s at the TTL from E1.

## Phase 4: Redundancy (plan 4)
Design: sections 8 (API failure), 9, 12 (rows 6 to 10, 19), 14.

Failures this phase handles: coordinator crash or pause (fenced leader lease, standby); API instance crash (second instance, client failover); one database node lost (replication plus the grace rule); two nodes lost (system stops instead of answering wrongly, N5).

- **Coordinator standby:** `coordinator_leader` lease, renew every 1 s with a 5 s TTL; standby tries to take it every 0.5 s; every reassignment checks holder and epoch; a deposed leader becomes standby. SIGTERM sets the lease to expire now.
- **Second API instance and client failover:** clients hold both addresses, retry on the other instance after a connection failure or 12 s timeout, with backoff, jitter and `Retry-After`. API SIGTERM stops accepting and finishes in-flight requests.
- **3-node database failure tests:** one node killed (row 9, uses the TTL and G from E1); two nodes killed (row 10, expect 503 for everything and no wrong answer).
- **Gray failure (row 6):** run it and document the measured unavailability as the limitation in section 16; detection from the API side stays future work unless you decide otherwise (open question).
- Combined run: random faults for 30 minutes.

**Exit check:** kill the coordinator, an API instance and one database node, one at a time and in the combined run, with zero invariant violations; standby takes over within about 5.5 s; two-node loss produces only 503s. Decision notes D2, D10, D11 written.

## Phase 5: Measure (plan 5)
Design: sections 5 (hypotheses, batching), 15 (systems compared, workloads, measurements, success criteria).

- **No-owner baseline:** same API and schema; any worker runs any transfer; source row locked with `SELECT ... FOR UPDATE`; standing orders claimed with `FOR UPDATE SKIP LOCKED`; round-robin routing with retry on the next worker; no coordinator, leases or epochs.
- **Batching (optional):** up to 16 queued client transfers of one account per transaction, per-transfer results, whole-batch retry only on epoch mismatch, 40001 or unknown commit. Only if time allows.
- **Workloads:** 100,000 accounts funded from a system account; uniform, hot source (Zipf), hot destination (Zipf), 10,000 daily standing orders with midnight inside a fault.
- **Measurements:** failover time (max and full distribution), throughput (1 to 6 workers), latency p50/p95/p99 with and without faults, retry rate, lost work, planned handover gap during a rolling restart, TTL sensitivity at 2, 5 and 10 s.
- **Hypotheses:** H1 (ownership beats the baseline on hot source), H2 (no gain on hot destination), H3 (baseline fails over faster); H1b only if batching is built.
- Keep raw results in files in the repo; make charts from scripts, not by hand.

**Exit check:** every success criterion in section 15 is met or reported with data (H1 to H3 confirmed or rejected either way); every number in the thesis has a script that reproduces it. Decision notes D1, D4 (with H1 and H3 data) and D13 final.

## Phase 6: Stretch
- Own Raft, only if Phases 1 to 5 are done and stable.

## Coverage: every design mechanism and its phase

| Mechanism | Design section | Phase |
| --- | --- | --- |
| Double-entry transfer in one serializable transaction | 7, D8 | 1 |
| Idempotency key, same-payload replay, 409 on other payload, rejected transfers stored | 7, D9 | 1 |
| Retries for 40001, 40003, 23505 with backoff and jitter; RETRY_EXHAUSTED as 503 | 7 | 1 |
| UNKNOWN_ACCOUNT as 404, not stored; `sys:` keys rejected with 400 | 7, 11 | 1 |
| Idempotent account creation (`create_key`), `partition_id = hash mod 64` | 5, 10, 11 | 1 |
| Balance (strong) and history (follower read) endpoints | 11, D10 | 1 |
| E1 and the choice of TTL and G | 15, 16 | 1 |
| Control tables, cold start | 8, 10 | 2.1 |
| Worker lease, renewal while the row exists, Holding, exit on 0 rows, ownership poll | 6, D5 | 2.2 |
| Coordinator check, grace rule, one-transaction reassignment, ownership history | 6, 8 | 2.3 |
| Rebalancing on join, unowned partitions, least-loaded assignment | 8 | 2.3 |
| Epoch fencing on the source partition only; `worker_id`, `epoch` on transfers | 5, 6, D6, D7 | 2.4 |
| API owner map, forwarding, 2 s attempt timeout, 10 s window, `Retry-After` | 4, 7, 8 | 2.5 |
| Per-account queues: attach, deadlines, bound, NOT_OWNER flush | 5, D12 | 2.6 |
| Planned move with re-read before NOT_OWNER | 8 | 2.7 |
| Standing orders, `scheduled_runs`, catch-up, database-time "today" | 7, D14 | 2.8 |
| Graceful shutdown and draining | 8, D15 | 2.9 |
| Changefeed commit timestamps for I6 (or sequence-counter fallback) | 15, D13 | 3 |
| Failpoints, test bed with Toxiproxy, fault injector | 14 | 3 |
| Load generator and client history log | 15 | 3 |
| Invariant checker I1 to I7, negative tests | 3, 15 | 3 |
| E2 | 15 | 3 |
| Coordinator standby with fenced leader lease | 9, D11 | 4 |
| Second API instance and client failover | 8 | 4 |
| One- and two-node database failures; gray failure documented | 12, 16 | 4 |
| No-owner baseline, batching (optional), benchmarks, H1 to H3 | 5, 15 | 5 |
| Own Raft | 1, D1 | 6 |

## Habits for every phase
- Test first; one commit per plan task; messages `feat:`, `fix:`, `test:`, `docs:`.
- Run the full `mvn test` before every commit. Never leave `main` red.
- Concurrency tests pass 50 runs in a row before a task is done.
- Write the plan for the next phase before starting it, and review it against both design documents.
- Copy each decision D1 to D15 into `docs/decisions/` when the code that depends on it is built (phase noted in each exit check).
- After each phase: a one-page note in the thesis folder (what was built, what failed, what you learned). This becomes thesis text.
- Bug found: failing test first, then fix.

## Thesis link
Phases 1 to 3 give the implementation chapter; Phases 3 to 5 give the evaluation chapter (E1, E2, fault scenarios, H1 to H3); the decision notes give the design-choices chapter.
