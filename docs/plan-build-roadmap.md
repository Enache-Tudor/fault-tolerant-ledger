# Build roadmap: fault-tolerant ledger (no deadline)

Goal: implement the design in `design-fault-tolerant-ledger.md` the way a real team would: small steps, tests first, always a working system. Phases follow the build order in the design. Move on only when the phase's exit check passes, not by date.

## Phase 0: Workshop setup
- JDK 25 (current LTS), Maven, Docker, git. Repo `ledger`, package `ro.ase.ledger`.
- GitHub repo with CI (GitHub Actions: `mvn verify` on every push). Red build = no merge.
- Work on short branches, merge via pull request even when alone (review your own diff first).
- `docs/decisions/` folder: one short note per decision (ADR). Copy from the design doc section 13.
- **Exit check:** an empty test passes in CI.

## Phase 1: Core ledger (plan 1, tasks 1-4)
- Task 1 schema and accounts, Task 2 idempotent transfer, Task 3 retries and unknown commits, Task 4 HTTP API.
- Test first, one commit per task.
- Spend the most care on Task 3 (concurrency tests): this is the base of experiment E1.
- **Exit check:** all five "Review Focus" cases in plan 1 have a passing test. Run the concurrency tests 50 times in a row with no flake.
- Then run E1 and write down the result.

## Phase 2: Coordinator, leases, fencing
- Write plan 2 first (use the same format as plan 1), then build it.
- Order inside: control tables, worker lease renewal, coordinator expiry and epoch raise, epoch check inside the transfer transaction, partition ownership and history, per-account queues, migration, graceful shutdown.
- **Exit check:** kill a worker mid-transfer; another worker takes over; money total unchanged.

## Phase 3: Proof tools
- Failpoints (code hooks that crash or pause at chosen lines).
- Invariant checker: entries sum to zero, no transfer applied twice, no confirmed transfer lost.
- Negative tests: a deliberately broken build that the checker must catch.
- Fault injection scenarios (the list in the design doc), changefeed spike, experiment E2.
- **Exit check:** every scenario passes, and every broken build is caught.

## Phase 4: Redundancy
- Coordinator standby, second API instance with client failover, 3-node CockroachDB failure tests.
- **Exit check:** kill the coordinator, an API instance and one database node, one at a time, with no lost money.

## Phase 5: Measure
- No-owner baseline, optional batching, benchmarks for failover time, throughput, latency and contention (H1 to H3).
- Keep raw results in files in the repo; make charts from scripts, not by hand.
- **Exit check:** every claim in the thesis has a number and a script that reproduces it.

## Phase 6: Stretch
- Own Raft, only if Phases 1-5 are done and stable.

## Habits for every phase
- Commit small, message `feat:`, `fix:`, `test:`, `docs:`.
- Write the plan for the next phase before starting it; review it against the design doc.
- After each phase: a one-page note in the thesis folder (what was built, what failed, what you learned). This becomes thesis text.
- Bug found? Write a failing test first, then fix.
- Never leave `main` red.

## Thesis link
Phases 1-3 give you the implementation chapter; Phase 5 gives the evaluation chapter; the decision notes give the design-choices chapter.
