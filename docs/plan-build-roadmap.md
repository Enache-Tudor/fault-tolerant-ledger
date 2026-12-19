# Build roadmap: fault-tolerant ledger (no deadline)

Goal: implement `docs/design-fault-tolerant-ledger.md` the way a real team would: small steps, tests first, always a working system. The design is the single source of truth. This roadmap only orders the work and sets an exit check for each step; for what to build, follow the design section named in each step. Phases follow the build order in design section 16, and phase numbers match plan numbers (Phase 2 = plan 2, and so on). Move on only when the phase's exit check passes, not by date. Each phase gets a walkthrough document when Tudor reaches it.

| Phase | Builds | Design build step | Status |
| --- | --- | --- | --- |
| 0 | Workshop setup | before step 1 | Done |
| 1 | Core ledger on one worker, then E1 | 1 | In progress (Task 1) |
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
Design: 5 (account to partition), 7 (transfer flow, errors and retries), 10 (plan 1 tables), 11, 15 (E1).

Failures this phase handles: client retries (idempotency key), serialization conflicts (40001 retry), unknown commit results (40003 retry plus key lookup), duplicate concurrent requests (23505 retry).

### 1.1 Plan 1, tasks 1 to 5
- `docs/plan-1-core-ledger.md`. Test first, one commit per task. Spend the most care on Task 3: its concurrency tests are the base of every later phase.
- Pin an exact CockroachDB image version in `DbTest` before Task 3's 50-run checks. Testcontainers, the PostgreSQL JDBC driver and Jackson are new dependencies: say why in the commit that adds each.
- The schema gaps found earlier (`create_key`, `partition_id`, `created_at`, entries index) are settled and now in the design (section 17). Plan 1 also builds UNKNOWN_ACCOUNT, RETRY_EXHAUSTED, `sys:` rejection and the three account endpoints (Tudor's decision, Dec 19, 2026).

### 1.2 Experiment E1: database node loss and lease renewals
- Design 15 (E1). Run before building the coordinator: the result sets the worker lease TTL and the grace period G, which Phase 2 depends on.
- Needs: a 3-node CockroachDB cluster in Docker Compose (first piece of the test bed, design 14), the `workers` table, and a minimal renewal loop. Build these as throwaway-quality but tested code; the real worker lease comes in 2.2.
- Keep raw results and the script in the repo. Record the chosen TTL and G in the design (section 6 timing defaults, section 17) with a decision note. If the stall forces a TTL that breaks the failover budget (design 8), raise it with your supervisor before Phase 2, using the E1 data.

**Exit check:**
- Every case in plan 1's "Review Focus" and every plan 1 test passes.
- Concurrency tests pass 50 runs in a row.
- E1 result recorded; TTL and G fixed in the design.

## Phase 2: Coordinator, leases, fencing (plan 2)
Design: 5, 6, 7 (standing orders), 8, 10 (plan 2 row), 11.

This is the largest phase. Write plan 2 first in plan 1's format; consider splitting it into plan 2a (2.1 to 2.5: ownership works end to end) and plan 2b (2.6 to 2.9). Each step has its own exit check so the system stays working between steps.

Failures this phase handles: worker crash, pause past its lease, or lost database link (lease expiry and reassignment); stale owner writing after it lost a partition (epoch fencing); database stall that outlasts the TTL (renewal-while-row-exists plus the grace rule); coordinator crash halfway through a reassignment (one transaction per dead worker).

| Step | Builds | Design | Exit check |
| --- | --- | --- | --- |
| 2.1 | Control tables, `worker_id` and `epoch` on `transfers`, cold-start setup | 8 (Cold start), 10 | Migration test shows 64 unowned partitions at epoch 0 and one leader row |
| 2.2 | Worker lease, Holding, exit on 0 rows, ownership poll | 6 (Worker lease, Ownership change: the poll, Worker lifecycle, Timing rules) | A test for each transition of the lifecycle diagram, with a controllable clock for the deadline |
| 2.3 | Coordinator check, grace rule, one-transaction reassignment, rebalancing, unowned partitions; leader-epoch check from day one (single coordinator) | 6 (Database stalls and the grace rule, Ownership change), 8 (Rebalancing) | Renewal racing the delete (one wins); a coordinator gap delays expiry by G; a dead worker's partitions move in one transaction with history rows; rebalancing converges with one move per check |
| 2.4 | Epoch fencing inside the transfer, source partition only | 5 (Transfers between partitions), 6 (Fencing check), D7 | Raising the epoch between poll and transfer gives NOT_OWNER and writes nothing; a transfer into a partition that is changing owner still succeeds |
| 2.5 | API owner map and forwarding | 4 (Components), 7 (Database errors and retries, last paragraph), 8 (Rebalancing, unowned) | End of plan 2a: with 3 workers and 1 coordinator, kill a worker mid-transfer; another takes over; the retry with the same key succeeds once; total money unchanged |
| 2.6 | Per-account queues, batching not built | 5 (Per-account queue), D12 | Attach, 409 on other payload, deadline drop, queue full, NOT_OWNER flush; concurrency tests 50 runs in a row |
| 2.7 | Planned partition moves | 8 (Planned partition move) | Under load, a rebalance moves a partition; no request fails; total money unchanged |
| 2.8 | Standing orders | 7 (Standing orders), 10, 11, D14 | Catch-up of several missed periods, an outage across midnight (by moving the zone), insufficient funds advancing the order, a duplicate run rejected by the primary key |
| 2.9 | Graceful shutdown | 8 (Graceful shutdown), D15 | Stop a worker under load; no request lost; handover gap well under the TTL |

**Phase 2 exit check:** kill a worker mid-transfer (2.5), rebalance under load (2.7), drain a worker (2.9) and kill the owner during a standing-order run; in each case another worker takes over, no transfer or run is applied twice, total money unchanged.

## Phase 3: Proof tools (plan 3)
Design: 12, 14, 15 (E2, invariant checker, negative tests, fault scenarios), D13.

Failures this phase handles: none new. It proves that the mechanisms of Phases 1 and 2 handle the failures of design 12, and that the checker would notice if they did not.

1. **Changefeed spike, first** (design 15, Invariant checker; D13). If `updated` is not the commit timestamp, the fallback in D13 applies: agree it with Tudor and record it in the design.
2. **Failpoints** (design 14, fault table).
3. **Full test bed** (design 14). Toxiproxy is a new tool: note why.
4. **Load generator** with the client history log (design 15, Workloads).
5. **Invariant checker** for I1 to I7 (design 3, 15).
6. **Negative tests** (design 15).
7. **Experiment E2** (design 15).
8. **Fault scenarios** of design 12 that need only one coordinator, one API and a healthy database (rows 1 to 5, 11 to 18, 20), run as design 15 (Fault scenarios) says.

**Exit check:** every scenario above ends with zero invariant violations; every broken build is caught; E2 result recorded; every kill-a-worker run fails over in under 10 s at the TTL from E1.

## Phase 4: Redundancy (plan 4)
Design: 8 (API failure, graceful shutdown of coordinator and API), 9, 12 (rows 6 to 10, 19), 14.

Failures this phase handles: coordinator crash or pause (fenced leader lease, standby); API instance crash (second instance, client failover); one database node lost (replication plus the grace rule); two nodes lost (system stops instead of answering wrongly, N5).

- Coordinator standby (design 9).
- Second API instance and client failover (design 8, API failure).
- 3-node database failure tests (design 12 rows 9 and 10).
- Gray failure (design 12 row 6, 16 Limitations): run it and report the measured unavailability.
- Combined run: random faults for 30 minutes (design 15).

**Exit check:** kill the coordinator, an API instance and one database node, one at a time and in the combined run, with zero invariant violations; standby takes over within about 5.5 s; two-node loss produces only 503s.

## Phase 5: Measure (plan 5)
Design: 5 (hypotheses, batching), 15 (systems compared, workloads, measurements, success criteria).

- No-owner baseline (design 15, Systems compared).
- Batching, optional (design 5, Per-account queue), only if time allows.
- Workloads, measurements and hypotheses exactly as design 15 lists them.
- Keep raw results in files in the repo; make charts from scripts, not by hand.

**Exit check:** every success criterion in design 15 is met or reported with data (H1 to H3 confirmed or rejected either way); every number in the thesis has a script that reproduces it.

## Phase 6: Stretch
- Own Raft, only if Phases 1 to 5 are done and stable.

## Coverage: every design mechanism and its phase

| Mechanism | Design section | Phase |
| --- | --- | --- |
| Double-entry transfer in one serializable transaction | 7, D8 | 1 |
| Idempotency key, same-payload replay, 409 on other payload, rejected transfers stored | 7, D9 | 1 |
| Retries for 40001, 40003, 23505 with backoff and jitter; RETRY_EXHAUSTED as 503 | 7 | 1 |
| UNKNOWN_ACCOUNT as 404, not stored; `sys:` keys rejected with 400 | 7, 11 | 1 |
| Idempotent account creation (`create_key`), `partition_id` | 5, 10, 11, D16 | 1 |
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
- Before a phase: write its plan (tasks and tests that point to design sections) and its walkthrough document.
- Anything that would differ from the design is agreed with Tudor first, then changed in the design, listed in section 17, and recorded in a decision note. Code never leads the design.
- After each phase: a one-page note in the thesis folder (what was built, what failed, what you learned). This becomes thesis text.
- Bug found: failing test first, then fix.

## Thesis link
Phases 1 to 3 give the implementation chapter; Phases 3 to 5 give the evaluation chapter (E1, E2, fault scenarios, H1 to H3); design section 13 and the decision notes give the design-choices chapter.
