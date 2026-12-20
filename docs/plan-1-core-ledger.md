# Core Ledger Implementation Plan (plan 1)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A single worker that performs correct, idempotent transfers on CockroachDB (design section 16, build step 1).

**Walkthrough:** `docs/walkthroughs/phase-1-core-ledger.md` explains every step of Tasks 2 to 5 in detail, with the design section for each step.

**Spec:** `docs/design-fault-tolerant-ledger.md` is the single source of truth. This plan only splits it into tasks and tests; it does not restate behavior. Where a task says "design 7, Database errors and retries", read that section and build exactly what it says. If a task seems to need something the design does not say, stop and ask.

**Tech Stack:** Java 25 (LTS), Maven, PostgreSQL JDBC driver, JUnit 5, Testcontainers (core module; CockroachDB started as a generic container, image pinned in `DbTest`), JDK HttpServer, Jackson.

**Not in this plan:** coordinator, leases, fencing, partitions table, queues, standing orders (plan 2 and later; roadmap).

## Global Constraints
The hard rules in `CLAUDE.md` and the invariants I1 to I5 in design section 3. Package `ro.ase.ledger`.

## Review Focus
- Same key, different payload: conflict, nothing applied (task 2)
- Same key sent concurrently: applied once (task 3)
- Opposite transfers A->B and B->A at once: both finish, total unchanged (task 3)
- Commit result unknown: retry returns the stored result (task 3)
- Zero, negative or self transfer: rejected (task 2)
- Same account `create_key` sent concurrently: one account (task 3)

---

### Task 1: Schema and accounts
**Design:** 5 (How an account maps to an owner), 10 (plan 1 row of "Which plan builds which table"), 11 (Account creation, D16).

**Files:** `pom.xml`, `src/main/resources/schema.sql`, `src/main/java/ro/ase/ledger/{Db,Accounts}.java`; test `src/test/java/ro/ase/ledger/{DbTest,AccountsTest}.java`

**Interfaces, produces:**
- `Db(DataSource ds)`, `void Db.migrate()`
- `UUID Accounts.create(String createKey, boolean allowNegative)`, `long Accounts.balance(UUID id)`
- `DbTest`: shared base class that starts the container and migrates

- [ ] Write failing test `newAccountHasZeroBalance`: `UUID id = accounts.create("acc-1", false); assertEquals(0L, accounts.balance(id));`
- [ ] Write failing test `sameCreateKeyReturnsSameAccount`: two calls with `"acc-1"` return the same id
- [ ] Run `mvn test`; expect compile failure
- [ ] Implement schema and classes
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: schema and accounts`

### Task 2: Idempotent transfer
**Design:** 7 (sequence diagram, without the epoch check, which comes in plan 2), D8, D9.

**Files:** Create `TransferService.java`, `TransferResult.java`; test `TransferServiceTest.java`

**Interfaces, produces:**
- `TransferResult transfer(String key, UUID from, UUID to, long amount)`
- `record TransferResult(Status status)`; `enum Status { APPLIED, INSUFFICIENT_FUNDS }`
- `class KeyConflictException extends RuntimeException`
- `class UnknownAccountException extends RuntimeException`
- Invalid input throws `IllegalArgumentException`

Tests use `a` and `b`; `a` is funded with 100 from an `allowNegative` account.

- [ ] Write failing tests:
  - `appliesOnce`: call `transfer("k1",a,b,40)` twice; both APPLIED; balances 60 and 40; two entries for `k1`, sum 0
  - `rejectsOverdraft`: amount 101 gives INSUFFICIENT_FUNDS; balances unchanged; repeating the key gives the same status even after more funding
  - `keyReuseWithOtherPayload`: `k1` with amount 40, then 41, throws KeyConflictException
  - `invalidInput`: amount 0, amount -1, and `from == to` throw IllegalArgumentException
  - `unknownAccount`: a random `to` id throws UnknownAccountException; nothing stored under the key, so the same key works once the account exists
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement: one transaction; look up key first, then check accounts and funds, write transfer, entries, balances
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: idempotent transfers`

### Task 3: Retries and unknown commits
**Design:** 7 (Database errors and retries).

**Files:** Create `TxRunner.java`; modify `TransferService.java`, `Accounts.java`; test `TxRunnerTest.java`, `ConcurrencyTest.java`

**Interfaces, produces:** `<T> T TxRunner.run(SqlWork<T> work)`; `interface SqlWork<T> { T apply(Connection c) throws SQLException; }`; `TxRunner(DataSource ds, int maxAttempts)`, default 10; `class RetryExhaustedException extends RuntimeException`

- [ ] Write failing tests:
  - `retriesSerializationFailure`: work throws SQLState `40001` twice, then returns 7; result 7, 3 calls
  - `givesUpAfterMaxAttempts`: work always throws `40001`; RetryExhaustedException after exactly 10 calls
  - `unknownCommitIsResolved`: wrap the connection so the first commit succeeds then throws SQLState `40003`; transfer returns APPLIED; balance moved once
  - `sameKeyConcurrently`: 20 threads, same call; all APPLIED; moved once
  - `oppositeDirections`: 50 transfers each way; all finish; `a + b` unchanged
  - `sameCreateKeyConcurrently`: 20 threads call `accounts.create("acc-x", false)`; all get the same id; one row
  - `sameCreateKeyOtherPayload` (in `AccountsTest`): same `create_key` with a different `allowNegative` throws KeyConflictException (design section 11, 409 rule for creation endpoints)
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement `TxRunner`; run both `TransferService.transfer` and `Accounts.create` through it
- [ ] Run `mvn test`; expect PASS; concurrency tests 50 runs in a row
- [ ] Commit `feat: transaction retries`

### Task 4: HTTP API for transfers
**Design:** 11 (header rules, "Responses for `POST /transfers`"; Bearer token check).

**Files:** Create `Api.java`, `Main.java`; test `ApiTest.java`

**Interfaces:** consumes `TransferService.transfer`. Produces `Api(TransferService s, String token, int port)`, `start()`, `stop()`, `port()`.

- [ ] Write failing tests, one per row of the design's response table that plan 1 can produce: 200, 422, 400 (including a `sys:` key), 401, 404, 409, 503 with `Retry-After` on RetryExhaustedException
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement; `Main` reads `DB_URL`, `API_TOKEN`, `PORT`
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: transfer API`

### Task 5: Account endpoints
**Design:** 11 (endpoint table rows for `POST /accounts`, `GET /accounts/{id}/balance`, `GET /accounts/{id}/entries`), D10.

**Files:** Modify `Api.java` (constructor also takes `Accounts`), `Accounts.java`; test `AccountApiTest.java`

- [ ] Write failing tests: `POST /accounts` twice with one key returns the same id; balance after a transfer is exact at once; entries appear after the follower-read delay (the test waits for it rather than expecting them at once)
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: account endpoints`

---

**Scope decided Dec 19, 2026:** Tudor chose to build the design's error cases (UNKNOWN_ACCOUNT, RETRY_EXHAUSTED, `sys:` keys, 404, 503) and the three account endpoints in plan 1.
