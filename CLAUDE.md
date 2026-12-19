# fault-tolerant-ledger

Bachelor thesis project (ASE Bucharest): a fault-tolerant system for accounts and transactions. Money moves correctly while workers crash, pause or lose their database link, and a failed worker's partitions move to a healthy worker within 10 seconds. You are an expert in distributed systems; explain trade-offs briefly and name the failure each mechanism handles.

## Stack
- Java 25 (LTS), Maven, plain JDBC. No Spring, no ORM.
- CockroachDB (serializable isolation) as the only datastore.
- JUnit 5 and Testcontainers. CockroachDB runs as a generic container with a pinned image in `DbTest`.
- Package `ro.ase.ledger`. Maven groupId `ro.ase`, artifactId `ledger`.

## Docs (read before designing or changing behavior)
- `docs/design-fault-tolerant-ledger.md`: the approved design and the single source of truth. Plans and walkthroughs point to its sections; changes to it are listed in its section 17.
- `docs/plan-build-roadmap.md`: phases, each with an exit check.
- `docs/plan-1-core-ledger.md`: the current plan, tasks 1 to 5.
If code and design disagree, stop and ask. Do not change the design silently, and do not suggest a deviation in passing: ask Tudor before coding it.

## Hard rules for the ledger
- Double-entry: the entries of a transfer sum to zero.
- A transfer applies at most once. A confirmed transfer is never lost.
- Every transfer needs an idempotency key. The key lookup, the entries and the balances are written in one serializable transaction.
- Money is `long` in minor units, one currency.
- Retry `40001` (serialization failure), `40003` (unknown commit result) and `23505` (duplicate key) with exponential backoff and jitter. Retrying is safe because every attempt looks up the key first.
- Never use floating point for money. Never catch and swallow SQL exceptions.

## Workflow
- Test first: write the failing test, run it, see it fail, then implement, then see it pass.
- One commit per plan task. Message format: `feat:`, `fix:`, `test:`, `docs:`.
- Bug found: write a failing test that reproduces it, then fix.
- Run the full `mvn test` before every commit. Never leave `main` red.
- Concurrency tests must pass 50 runs in a row with no flakiness before a task is done.
- Do not add dependencies without saying why.

## Commands
- `mvn test`: all tests (needs Docker running)
- `mvn -Dtest=AccountsTest test`: one test class

## Status
- Phase 0 (Maven project, smoke test, CI running `mvn verify`) is set up. No ledger code yet.
- Next: Task 1 (schema and accounts), then Task 2 (idempotent transfer), then Task 3 (retries, unknown commits, concurrency), then Task 4 (HTTP API).
- Later plans: 2 coordinator, leases and fencing; 3 fault injection and invariant checker; 4 standby and 3-node failures; 5 benchmarks. Own Raft is a stretch goal.

## Style
- Small classes, no clever abstractions. Clear names beat comments.
- When a design decision is made, add a short note in `docs/decisions/` with the alternatives considered.
