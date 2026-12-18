# Core Ledger Implementation Plan (plan 1)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A single worker that performs correct, idempotent transfers on CockroachDB.

**Architecture:** Plain Java service over JDBC. Each transfer is one serializable transaction writing the idempotency record, ledger entries and balances. Coordinator, leases and fencing come in plan 2.

**Tech Stack:** Java 25 (current LTS), Maven, PostgreSQL JDBC driver, JUnit 5, Testcontainers (core module; CockroachDB started as a generic container, image pinned in `DbTest`), JDK HttpServer, Jackson.

**Spec:** `docs/design-fault-tolerant-ledger.md` (build order step 1)

Later plans: 2 coordinator, leases, fencing, migration; 3 fault injection and invariant checker; 4 standby and 3-node failures; 5 benchmarks. Raft is a stretch.

## Global Constraints
- Serializable isolation; double-entry ledger; ledger entries sum to zero
- A transfer applies at most once; a confirmed transfer is never lost
- Every transfer requires an idempotency key
- Money is `long` in minor units, single currency (planner's choice)
- Package `ro.ase.ledger`

## Review Focus
- Same key, different payload: conflict, nothing applied (task 2)
- Same key sent concurrently: applied once (task 3)
- Opposite transfers A->B and B->A at once: both finish, total unchanged (task 3)
- Commit result unknown: retry returns the stored result (task 3)
- Zero, negative or self transfer: rejected (task 2)

---

### Task 1: Schema and accounts
**Files:** Create `pom.xml`, `src/main/resources/schema.sql`, `src/main/java/ro/ase/ledger/{Db,Accounts}.java`; test `src/test/java/ro/ase/ledger/{DbTest,AccountsTest}.java`

**Interfaces, produces:**
- `Db(DataSource ds)`, `void Db.migrate()`
- `void Accounts.create(UUID id, boolean allowNegative)`, `long Accounts.balance(UUID id)`
- Tables: `accounts(id, balance, allow_negative)`, `transfers(idem_key PK, from_id, to_id, amount, status)`, `entries(id, idem_key, account_id, amount)`
- `DbTest`: shared base class that starts the container and migrates

- [ ] Write failing test `newAccountHasZeroBalance`: `accounts.create(id,false); assertEquals(0L, accounts.balance(id));`
- [ ] Run `mvn test`; expect compile failure
- [ ] Implement schema and classes
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: schema and accounts`

### Task 2: Idempotent transfer
**Files:** Create `TransferService.java`, `TransferResult.java`; test `TransferServiceTest.java`

**Interfaces, produces:**
- `TransferResult transfer(String key, UUID from, UUID to, long amount)`
- `record TransferResult(Status status)`; `enum Status { APPLIED, INSUFFICIENT_FUNDS }`
- `class KeyConflictException extends RuntimeException`
- Invalid input throws `IllegalArgumentException`

Tests use `a` and `b`; `a` is funded with 100 from an `allowNegative` account.

- [ ] Write failing tests:
  - `appliesOnce`: call `transfer("k1",a,b,40)` twice; both APPLIED; balances 60 and 40; two entries for `k1`, sum 0
  - `rejectsOverdraft`: amount 101 gives INSUFFICIENT_FUNDS; balances unchanged; repeating the key gives the same status even after more funding
  - `keyReuseWithOtherPayload`: `k1` with amount 40, then 41, throws KeyConflictException
  - `invalidInput`: amount 0, amount -1, and `from == to` throw IllegalArgumentException
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement: one transaction; look up key first, then check funds, write transfer, entries, balances
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: idempotent transfers`

### Task 3: Retries and unknown commits
**Files:** Create `TxRunner.java`; modify `TransferService.java`; test `TxRunnerTest.java`, `ConcurrencyTest.java`

**Interfaces, produces:** `<T> T TxRunner.run(SqlWork<T> work)`; `interface SqlWork<T> { T apply(Connection c) throws SQLException; }`; `TxRunner(DataSource ds, int maxAttempts)`, default 10

- [ ] Write failing tests:
  - `retriesSerializationFailure`: work throws SQLState `40001` twice, then returns 7; result 7, 3 calls
  - `unknownCommitIsResolved`: wrap the connection so the first commit succeeds then throws SQLState `40003`; transfer returns APPLIED; balance moved once
  - `sameKeyConcurrently`: 20 threads, same call; all APPLIED; moved once
  - `oppositeDirections`: 50 transfers each way; all finish; `a + b` unchanged
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement: retry `40001`, `40003`, `23505` with exponential backoff and jitter; safe because every attempt looks up the key first
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: transaction retries`

### Task 4: HTTP API with token check
**Files:** Create `Api.java`, `Main.java`; test `ApiTest.java`

**Interfaces:** consumes `TransferService.transfer`. Produces `Api(TransferService s, String token, int port)`, `start()`, `stop()`, `port()`. `POST /transfers`, headers `Authorization: Bearer <token>`, `Idempotency-Key`; body `{"from","to","amount"}`.

- [ ] Write failing tests: valid request 200 `{"status":"APPLIED"}`; wrong token 401; missing key or invalid input 400; key conflict 409; insufficient funds 422
- [ ] Run `mvn test`; expect FAIL
- [ ] Implement; `Main` reads `DB_URL`, `API_TOKEN`, `PORT`
- [ ] Run `mvn test`; expect PASS
- [ ] Commit `feat: transfer API`
