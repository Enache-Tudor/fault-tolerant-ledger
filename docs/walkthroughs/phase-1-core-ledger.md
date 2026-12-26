# Phase 1 walkthrough: plan 1, Tasks 2 to 5

This is a step-by-step guide. You type every file yourself. The code below is a guide to type from and understand, not to paste blindly. Each step names the design section it implements, so you can check the rule yourself in `docs/design-fault-tolerant-ledger.md`. The design is the single source of truth: if this guide and the design ever disagree, the design wins. Stop and ask.

Task 1 is done (commit `97bc66e`). Its walkthrough is in the project files (`plan1/task1-walkthrough.md`).

---

## Part 0: things to understand before Task 2

Read these five ideas once. Every task below uses them.

### 0.1 A transaction is "all or nothing"
A transfer writes four things: one `transfers` row, two `entries` rows and two balance updates. If the program crashes after writing two of them, money would be wrong. A transaction groups them: either all commit or none do.

In JDBC you control it like this:

```java
try (Connection c = ds.getConnection()) {
    c.setAutoCommit(false);          // start a transaction: nothing is saved until commit()
    try {
        // ... several statements ...
        c.commit();                  // save all of them at once
    } catch (SQLException | RuntimeException e) {
        c.rollback();                // throw away everything since setAutoCommit(false)
        throw e;                     // never swallow the error (CLAUDE.md)
    }
}
```

Your current `Accounts.create` uses two separate connections, so the lookup and the insert are two transactions. Design section 11 ("Account creation") says one transaction. You fix this in Task 3, when everything runs through `TxRunner`.

### 0.2 Serializable isolation (design section 3, D2, D8)
CockroachDB runs every transaction as if transactions ran one after another, even when they run at the same time. When it cannot keep that promise, it aborts one of them with SQLState `40001` ("please retry"). Nothing that transaction wrote is kept. So a `40001` is normal, not a bug: you just run the whole transaction again.

### 0.3 SQLState: how you know which error happened
Every `SQLException` has `e.getSQLState()`, a 5-character code. The ones you care about (design section 7, "Database errors and retries"):

| SQLState | Meaning | What you do |
| --- | --- | --- |
| `40001` | Serialization conflict, nothing written | Retry the whole transaction |
| `40003` | The commit may or may not have happened | Retry; the key lookup tells you which |
| `23505` | Unique key already exists (another request with the same key won) | Retry; the key lookup finds its result |
| starts with `08` | Connection lost | Retry (design: "connection lost during COMMIT") |

### 0.4 The idempotency key (design section 7, D9)
The client sends a unique key with every transfer. The first thing the transaction does is look the key up:
- Not found: do the transfer and store the key in the same transaction.
- Found with the same payload (`from`, `to`, `amount`): return the stored result, write nothing.
- Found with a different payload: conflict (409).

Because the key is stored in the same transaction as the money, "key saved" and "money moved" are always both true or both false. That is why a retry can never move money twice (invariant I3).

### 0.5 Double entry (design section 3, I1 and I2)
Every applied transfer writes two `entries` rows: `-amount` for the source and `+amount` for the destination. They sum to zero, so the total money in the system never changes. The `balance` column is a cached copy and must always equal the sum of that account's entries.

---

## Task 2: Idempotent transfer

**Design:** section 7 (the sequence diagram, without the epoch check, which comes in plan 2), D8, D9.
**Goal:** `transfer(key, from, to, amount)` moves money once, stores rejections, and rejects bad input.

### Step 2.1: the result types
Create `src/main/java/ro/ase/ledger/TransferResult.java`:

```java
public record TransferResult(Status status) {
    public enum Status { APPLIED, INSUFFICIENT_FUNDS }
}
```

Why only two statuses: these are the two outcomes the design stores under the key (section 10, `transfers.status`). Everything else is an error that stores nothing, so it is an exception.

Create two exception classes, each one line plus a constructor:

```java
public class KeyConflictException extends RuntimeException {
    public KeyConflictException(String key) { super("key already used with another payload: " + key); }
}
```

```java
public class UnknownAccountException extends RuntimeException {
    public UnknownAccountException(UUID id) { super("unknown account " + id); }
}
```

They extend `RuntimeException` so you do not have to declare them everywhere. The API in Task 4 turns them into 409 and 404.

### Step 2.2: write the failing tests (red)
Create `src/test/java/ro/ase/ledger/TransferServiceTest.java`. It extends `DbTest`, like `AccountsTest`.

Setup for every test: a system account that may go negative, and two normal accounts `a` and `b`. `a` gets 100 from the system account, using the service itself:

```java
class TransferServiceTest extends DbTest {
    private final Accounts accounts = new Accounts(ds);
    private final TransferService service = new TransferService(ds);
    private UUID system, a, b;

    @BeforeEach
    void setUp() throws Exception {
        system = accounts.create(UUID.randomUUID().toString(), true);
        a = accounts.create(UUID.randomUUID().toString(), false);
        b = accounts.create(UUID.randomUUID().toString(), false);
        service.transfer(UUID.randomUUID().toString(), system, a, 100);
    }
}
```

Random keys and fresh accounts in every test mean tests never see each other's data, and you never need to clean the database.

Now the tests. Write them one by one.

1. `appliesOnce`: call `transfer("k1-" + random, a, b, 40)` twice with the same key. Both return `APPLIED`. `balance(a) == 60`, `balance(b) == 40`. There are exactly two entries for the key and they sum to 0.
   To count entries, use a small helper in the test:
   ```java
   private long[] countAndSum(String key) throws SQLException {
       try (Connection c = ds.getConnection();
            PreparedStatement ps = c.prepareStatement(
                "SELECT count(*), coalesce(sum(amount), 0) FROM entries WHERE idem_key = ?")) {
           ps.setString(1, key);
           try (ResultSet rs = ps.executeQuery()) {
               rs.next();
               return new long[] { rs.getLong(1), rs.getLong(2) };
           }
       }
   }
   ```
2. `rejectsOverdraft`: transfer 101 from `a` gives `INSUFFICIENT_FUNDS`; both balances unchanged; no entries for that key. Then fund `a` with 500 more (new key), and repeat the 101 transfer with the **old** key: still `INSUFFICIENT_FUNDS`. This proves the rejection is stored (design section 7: "a retry returns the same answer even if the account is funded later").
3. `keyReuseWithOtherPayload`: key `k` with amount 40, then key `k` with amount 41: `assertThrows(KeyConflictException.class, ...)`. Balance of `a` is 60 (only the first applied).
4. `invalidInput`: amount 0, amount -1, and `from == to` each throw `IllegalArgumentException`. Use `assertThrows` three times.
5. `unknownAccount`: `transfer(k, a, UUID.randomUUID(), 10)` throws `UnknownAccountException`. Nothing is stored: then create a real account `c` and call `transfer(k, a, c, 10)` with the **same** key. It returns `APPLIED` (design section 7: "A request naming an unknown account is not stored").

Run `mvn -Dtest=TransferServiceTest test`. Expected: compile error (`TransferService` does not exist). That is red.

### Step 2.3: stub, then a real failure
Create `TransferService` with a constructor `TransferService(DataSource ds)` and a method
`public TransferResult transfer(String key, UUID from, UUID to, long amount) throws SQLException` that throws `UnsupportedOperationException`. Run again: the tests fail at runtime. Good.

### Step 2.4: implement `transfer`
Follow the design's sequence diagram in section 7 from top to bottom. Every numbered step below is one box in that diagram.

**1. Validate before touching the database.** Throw `IllegalArgumentException` when:
- `key` is null or blank,
- `amount <= 0`,
- `from.equals(to)`.

(Rejecting client keys that start with `sys:` is the API's job in Task 4, not the service's: standing orders in plan 2 will call this service with `sys:` keys. Design section 7, "Key separation".)

**2. Open one transaction** (pattern from 0.1).

**3. Look up the key.**
```sql
SELECT from_id, to_id, amount, status FROM transfers WHERE idem_key = ?
```
- Row found and `from`, `to`, `amount` all equal: return `new TransferResult(Status.valueOf(status))`. The transaction wrote nothing; commit or roll back, both are fine.
- Row found, anything different: throw `KeyConflictException`.
- No row: continue.

Read UUIDs back with `rs.getObject("from_id", UUID.class)`.

**4. Read both accounts.**
```sql
SELECT id, balance, allow_negative FROM accounts WHERE id IN (?, ?)
```
Put the rows in local variables. If the source or the destination is missing, throw `UnknownAccountException` with the missing id. Because you throw before writing anything, the rollback leaves nothing under the key.

Note: a plain `SELECT`, not `SELECT ... FOR UPDATE`. Serializable isolation already protects you (if someone changes the balance between your read and your commit, CockroachDB aborts one of you with `40001`). Design section 5 explains why owners never use `FOR UPDATE`.

**5. Check funds.** If the source is not `allow_negative` and `balance < amount`:
```sql
INSERT INTO transfers (idem_key, from_id, to_id, amount, status) VALUES (?, ?, ?, ?, 'INSUFFICIENT_FUNDS')
```
commit, return `INSUFFICIENT_FUNDS`. No entries, no balance change.

**6. Apply.** Otherwise, in this order, then commit and return `APPLIED`:
```sql
INSERT INTO transfers (idem_key, from_id, to_id, amount, status) VALUES (?, ?, ?, ?, 'APPLIED');
INSERT INTO entries (idem_key, account_id, amount) VALUES (?, ?, ?), (?, ?, ?);   -- -amount for from, +amount for to
UPDATE accounts SET balance = balance - ? WHERE id = ?;                          -- from
UPDATE accounts SET balance = balance + ? WHERE id = ?;                          -- to
```
Each line is its own `PreparedStatement`. Do the arithmetic in SQL (`balance - ?`), not in Java, so you never write a stale value.

**Tips for keeping it small:** one public `transfer` method that opens the transaction, plus private methods `findExisting(c, key)`, `readAccounts(c, from, to)`, `insertTransfer(c, ...)`, `applyEntries(c, ...)`. Each private method takes the `Connection` as its first parameter, so they all run in the same transaction. That shape is exactly what Task 3 needs.

Run `mvn -Dtest=TransferServiceTest test`. Expected: green.

### Step 2.5: exit check and commit
1. Full `mvn test`: all green.
2. `git commit -m "feat: idempotent transfers"`.

**What can go wrong:**
- `appliesOnce` sees 4 entries: the key lookup did not find the first transfer. Check you look up by `idem_key` and compare the payload correctly.
- `sum(amount)` type error: CockroachDB returns `DECIMAL` for `sum` of an `INT8`; `rs.getLong` converts it. If it complains, use `rs.getBigDecimal(2).longValueExact()`.
- `unknownAccount` second call gives `KeyConflictException`: you stored something under the key before throwing. Throw before any `INSERT`.

---

## Task 3: Retries and unknown commits

**Design:** section 7 ("Database errors and retries"), CLAUDE.md hard rules.
**Goal:** every transaction is retried on `40001`, `40003`, `23505` and lost connections, with backoff, up to 10 attempts. Concurrent requests with the same key still apply once.

This is the most important task of plan 1. Every later phase stands on it. Take your time.

### Step 3.1: pin the exact database image (decision 0001)
Run:
```
docker run --rm cockroachdb/cockroach:latest-v26.2 version
```
It prints the exact version, for example `v26.2.x`. Put that exact tag in `DbTest` instead of `latest-v26.2`. Now a test run today and a test run in three months use the same database. Commit this on its own: `test: pin CockroachDB image`.

### Step 3.2: the interfaces
```java
@FunctionalInterface
public interface SqlWork<T> {
    T apply(Connection c) throws SQLException;
}
```

```java
public class RetryExhaustedException extends RuntimeException {
    public RetryExhaustedException(int attempts, SQLException last) {
        super("gave up after " + attempts + " attempts", last);
    }
}
```
Passing `last` as the cause keeps the real database error visible (never swallow).

### Step 3.3: write the `TxRunnerTest` tests (red)
These need no tricks, only a counter:

1. `retriesSerializationFailure`:
   ```java
   AtomicInteger calls = new AtomicInteger();
   int result = new TxRunner(ds, 10).run(c -> {
       if (calls.incrementAndGet() <= 2) throw new SQLException("conflict", "40001");
       return 7;
   });
   assertEquals(7, result);
   assertEquals(3, calls.get());
   ```
   `new SQLException(message, sqlState)` lets you fake any SQLState.
2. `givesUpAfterMaxAttempts`: the work always throws `40001`. `assertThrows(RetryExhaustedException.class, ...)`, and `calls.get() == 10`.
3. `doesNotRetryOtherErrors`: the work throws `new SQLException("bad", "42601")` (syntax error). It is thrown as is, after exactly 1 call. This proves you only retry what the design says.
4. `doesNotRetryRuntimeExceptions`: the work throws `KeyConflictException`. Thrown at once, 1 call.

Tip: to keep these tests fast, give `TxRunner` a second constructor that takes the base delay, and use 1 ms in tests.

### Step 3.4: implement `TxRunner`
```java
public class TxRunner {
    private final DataSource ds;
    private final int maxAttempts;

    public TxRunner(DataSource ds, int maxAttempts) { ... }

    public <T> T run(SqlWork<T> work) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return runOnce(work);
            } catch (SQLException e) {
                if (!isRetryable(e)) throw e;
                if (attempt == maxAttempts) throw new RetryExhaustedException(attempt, e);
            }
            sleepBeforeRetry(attempt);
        }
    }

    private <T> T runOnce(SqlWork<T> work) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.apply(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                rollback(c, e);
                throw e;
            }
        }
    }
}
```

Why two methods: `getConnection()` itself can fail (database restarting, connection refused). Because the whole `runOnce` sits inside the `try`, that failure is retried too. A `RuntimeException` (like `KeyConflictException`) is not caught by `catch (SQLException e)`, so it goes straight to the caller with no retry.

The three helpers:

- `isRetryable(SQLException e)`: `state` = `e.getSQLState()`; true if it equals `40001`, `40003` or `23505`, or starts with `08`. Watch for `null` (some driver errors have no state).
- `rollback(Connection c, Exception original)`: call `c.rollback()`; if that itself throws (the connection is already dead), add it with `original.addSuppressed(rollbackError)` instead of hiding the original error. That is the "never swallow" rule applied to a broken connection.
- `sleepBeforeRetry(int attempt)`: exponential backoff with full jitter:
  ```java
  long cap = Math.min(1000, 10L << (attempt - 1));     // 10, 20, 40, ... ms, at most 1 s
  long delay = ThreadLocalRandom.current().nextLong(cap + 1);
  Thread.sleep(delay);
  ```
  Catch `InterruptedException`, call `Thread.currentThread().interrupt()`, and throw a `RuntimeException` wrapping it.

Why jitter: if 20 threads conflict and all wait exactly 10 ms, they collide again. Random waits spread them out.

Why retrying is safe: every attempt starts again from the key lookup (0.4). If the earlier attempt committed, the lookup finds it and returns the stored result.

Run `mvn -Dtest=TxRunnerTest test`: green.

### Step 3.5: move `TransferService` and `Accounts` onto `TxRunner`
- Change the constructors to `TransferService(TxRunner tx)` and `Accounts(TxRunner tx)`.
- `transfer(...)` becomes: validate, then `return tx.run(c -> doTransfer(c, key, from, to, amount));` where `doTransfer` holds the body of Task 2 without `setAutoCommit`, `commit` or `rollback` (the runner does those now).
- `Accounts.create(...)` becomes one `tx.run(c -> ...)` with the lookup and the insert inside. This fixes the two-connection issue from 0.1.
- `Accounts.create` also needs the 409 rule (design section 11: creation endpoints use the same 409 rule): if the key exists with a **different** `allowNegative`, throw `KeyConflictException`. Add the test `sameCreateKeyOtherPayload` to `AccountsTest` first.
- Update the setup lines in `AccountsTest` and `TransferServiceTest`: `TxRunner tx = new TxRunner(ds, 10);`.

Run the full `mvn test`: everything from Task 1 and 2 still green.

### Step 3.6: the unknown-commit test (`40003`)
You need a connection whose `commit()` really commits and then lies: it throws `40003`. Java's built-in `java.lang.reflect.Proxy` does this without any new dependency. Put this helper in the test folder:

```java
final class LyingCommitDataSource {
    static DataSource wrap(DataSource real, AtomicBoolean lieOnce) {
        return (DataSource) Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
            (proxy, method, args) -> {
                Object result = invoke(real, method, args);
                if (method.getName().equals("getConnection")) {
                    return wrapConnection((Connection) result, lieOnce);
                }
                return result;
            });
    }

    private static Connection wrapConnection(Connection real, AtomicBoolean lieOnce) {
        return (Connection) Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
            (proxy, method, args) -> {
                Object result = invoke(real, method, args);
                if (method.getName().equals("commit") && lieOnce.compareAndSet(true, false)) {
                    throw new SQLException("result is ambiguous", "40003");
                }
                return result;
            });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();       // rethrow the real SQLException, not the reflection wrapper
        }
    }
}
```

Test `unknownCommitIsResolved` (in `ConcurrencyTest` or its own class):
1. Set up accounts with the normal `ds`.
2. `AtomicBoolean lie = new AtomicBoolean(true);` and build a `TransferService` on `new TxRunner(LyingCommitDataSource.wrap(ds, lie), 10)`.
3. Transfer 40 from `a` to `b`. It returns `APPLIED`.
4. `balance(a) == 60`: the money moved **once**, even though the first commit "failed" and the runner retried. The retry found the key.

### Step 3.7: concurrency tests (`ConcurrencyTest`)
These prove the hard rules under real parallel load.

How to start many threads at the same moment:
```java
ExecutorService pool = Executors.newFixedThreadPool(20);
CountDownLatch start = new CountDownLatch(1);
List<Future<TransferResult>> futures = new ArrayList<>();
for (int i = 0; i < 20; i++) {
    futures.add(pool.submit(() -> { start.await(); return service.transfer(key, a, b, 40); }));
}
start.countDown();                       // release all threads together
for (Future<TransferResult> f : futures) {
    assertEquals(Status.APPLIED, f.get(60, TimeUnit.SECONDS).status());
}
pool.shutdown();
```
`f.get()` rethrows any exception from the thread, so a failure inside a thread fails the test.

1. `sameKeyConcurrently`: 20 threads, same key, same payload. All `APPLIED`. `balance(a) == 60`, two entries for the key. (One thread inserts; the others hit `23505` or `40001`, retry, find the key.)
2. `oppositeDirections`: fund `a` and `b` with 100 each. 50 transfers of 1 from `a` to `b` and 50 from `b` to `a`, all at once, each with its own key. All finish without exception. `balance(a) + balance(b) == 200`, and each balance equals the sum of its entries (I2).
3. `sameCreateKeyConcurrently`: 20 threads call `accounts.create(key, false)` with the same key. All return the same id. `SELECT count(*) FROM accounts WHERE create_key = ?` is 1.

If a test fails with `RetryExhaustedException`, contention is higher than 10 attempts can absorb: tell me the numbers before changing anything (the 10 comes from design section 7).

### Step 3.8: 50 runs in a row (CLAUDE.md rule)
```
for i in $(seq 1 50); do echo "run $i"; mvn -q -Dtest='ConcurrencyTest,TxRunnerTest' test || break; done
```
It stops at the first failure. Each run starts a container, so this takes a while; leave it running. If any run fails, it is a real bug (a race), not bad luck: write down the output and debug it before committing.

### Step 3.9: exit check and commit
1. Full `mvn test`: green.
2. 50 runs in a row passed.
3. `git commit -m "feat: transaction retries"`.

---

## Task 4: HTTP API for transfers

**Design:** section 11 (header rules and "Responses for `POST /transfers`"), section 7 ("Key separation").
**Goal:** `POST /transfers` over HTTP, with exactly the status codes of the design's table.

### Step 4.1: add Jackson (new dependency, say why)
Jackson turns the JSON body into Java values and back. The JDK has no JSON parser. Add to `pom.xml`:
```xml
<dependency>
    <groupId>com.fasterxml.jackson.core</groupId>
    <artifactId>jackson-databind</artifactId>
    <version>2.23.1</version>
</dependency>
```
2.23.1 is the latest 2.x on Maven Central today. (Jackson 3 exists under `tools.jackson`, but most examples online are 2.x, which is easier while learning.) Commit message mentions why: "JSON parsing for the HTTP API".

### Step 4.2: the status code table you must produce
From design section 11. Check in this order, because the first failing rule decides the answer:

| Order | Check | Status |
| --- | --- | --- |
| 1 | `Authorization` is not exactly `Bearer <token>` | 401 |
| 2 | `Idempotency-Key` missing, blank, or starts with `sys:` | 400 |
| 3 | Body is not valid JSON, or `from`/`to` are not UUIDs, or `amount` is missing | 400 |
| 4 | Service throws `IllegalArgumentException` (amount not positive, `from == to`) | 400 |
| 5 | Service throws `UnknownAccountException` | 404 |
| 6 | Service throws `KeyConflictException` | 409 |
| 7 | Service throws `RetryExhaustedException` | 503 with header `Retry-After: 1` |
| 8 | Result `APPLIED` | 200 `{"status":"APPLIED"}` |
| 9 | Result `INSUFFICIENT_FUNDS` | 422 `{"status":"INSUFFICIENT_FUNDS"}` |

Not in the design yet, so not decided: what body error responses carry, and what to answer for an unexpected error (for example a non-retryable `SQLException`). I asked Tudor in the thread. Until then, tests check only status codes, and an unexpected error should not be caught silently: let it reach the server's top-level handler (step 4.4).

### Step 4.3: write the failing tests (red)
`ApiTest extends DbTest`. In `@BeforeEach`: create accounts as in Task 2, build the service, start `new Api(service, "test-token", 0)` (port 0 means "pick any free port"), and read `api.port()`. In `@AfterEach`: `api.stop()`.

Send requests with the JDK's own client:
```java
HttpClient client = HttpClient.newHttpClient();

HttpResponse<String> post(String token, String key, String json) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + api.port() + "/transfers"))
        .POST(HttpRequest.BodyPublishers.ofString(json));
    if (token != null) b.header("Authorization", "Bearer " + token);
    if (key != null) b.header("Idempotency-Key", key);
    return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
}
```

One test per row of the table: valid 200; wrong token 401; missing token 401; missing key 400; `sys:abc` key 400; amount 0 400; broken JSON 400; unknown account 404; same key other amount 409; amount too big 422.
For 503 you need `RetryExhaustedException`: build the API on a `TransferService` whose `TxRunner` uses a `DataSource` that always fails, with a 1 ms base delay so the test is fast:
```java
DataSource alwaysConflicts = (DataSource) Proxy.newProxyInstance(
    DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
    (proxy, method, args) -> { throw new SQLException("conflict", "40001"); });
```
Assert 503 and that the `Retry-After` header is present.

Build JSON strings in tests by hand, for example
`"{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":40}"`.

### Step 4.4: implement `Api`
Use the JDK's built-in server (`com.sun.net.httpserver.HttpServer`). No framework (CLAUDE.md: no Spring).

```java
public class Api {
    private final HttpServer server;

    public Api(TransferService transfers, String token, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/transfers", exchange -> handleTransfer(exchange, transfers, token));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());   // one cheap thread per request
    }

    public void start() { server.start(); }
    public void stop()  { server.stop(0); }
    public int port()   { return server.getAddress().getPort(); }
}
```

`handleTransfer` walks the table of 4.2 top to bottom. Useful calls:
- `exchange.getRequestMethod()`: only `POST` is defined by the design.
- `exchange.getRequestHeaders().getFirst("Authorization")`
- `exchange.getRequestBody().readAllBytes()`
- Parse: `JsonNode body = new ObjectMapper().readTree(bytes);` then `body.get("from")`. A missing field gives `null`: check it. `UUID.fromString` throws `IllegalArgumentException` on a bad UUID: map to 400. A bad JSON body throws `JsonProcessingException`: map to 400.
- Send: `exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();`

Keep `ObjectMapper` in a field; it is thread-safe and expensive to create.

Small, clear structure: one method per row group, for example `checkToken`, `readKey`, `readBody`, `send`. A small private record `TransferRequest(UUID from, UUID to, long amount)` keeps the parsed body.

### Step 4.5: `Main`
Reads `DB_URL`, `API_TOKEN`, `PORT` from `System.getenv`, builds a `PGSimpleDataSource` like `DbTest` does, runs `new Db(ds).migrate()`, builds `TxRunner`, `TransferService`, `Api`, and calls `start()`. If a variable is missing, fail at once with a clear message. No test needed for `Main`; it only wires things.

### Step 4.6: exit check and commit
Full `mvn test` green, then `git commit -m "feat: transfer API"`.

---

## Task 5: Account endpoints

**Design:** section 11 (endpoint table: `POST /accounts`, `GET /accounts/{id}/balance`, `GET /accounts/{id}/entries`), D10, D16.
**Goal:** the three account endpoints, served directly from the database (no owner needed, design section 11: "Reads and creations never go through a worker").

### Step 5.1: what each endpoint does

| Endpoint | Behavior | Consistency (D10) |
| --- | --- | --- |
| `POST /accounts`, body `{"allowNegative": true/false}`, `Idempotency-Key` | `accounts.create(key, allowNegative)`; 200 `{"id": "..."}`. Same 401/400/409 rules as transfers (including `sys:` keys: 400) | Strong |
| `GET /accounts/{id}/balance` | 200 `{"balance": n}` | Strong: a normal `SELECT` |
| `GET /accounts/{id}/entries?limit=n` | 200, a JSON list of `{"key", "amount", "createdAt"}`, newest first | Follower read, a few seconds stale |

Decided Dec 23, 2026 (D19, design section 11, "Rules for the account endpoints"): an unknown account answers 404, a wrong method answers 405, and `limit` is 50 by default and 200 at most (otherwise 400).

### Step 5.2: the follower read
```sql
SET TRANSACTION AS OF SYSTEM TIME follower_read_timestamp();

SELECT idem_key, amount, created_at
FROM entries
WHERE account_id = ?
ORDER BY created_at DESC
LIMIT ?
```
`SET TRANSACTION AS OF SYSTEM TIME` is the first statement of the transaction; every read after it sees the database at that time. `follower_read_timestamp()` is about 4 to 5 seconds in the past, so any replica can answer without asking the leader: cheaper, but stale (design D10 explains the trade-off). Run both statements through `TxRunner`: a historical read cannot conflict, but the connection can still be lost, and `TxRunner` retries that. (Writing `AS OF SYSTEM TIME` inside the `SELECT` works only with auto-commit on; inside a transaction CockroachDB answers `inconsistent AS OF SYSTEM TIME timestamp`.)

If CockroachDB answers with a license error for `follower_read_timestamp()`, stop and paste it in the thread: it affects the design (section 16, licence risk).

### Step 5.3: tests first, then code
`AccountApiTest extends DbTest`:
1. `POST /accounts` twice with the same key: same id both times.
2. Same key, different `allowNegative`: 409.
3. Balance after a transfer is exact immediately (strong read).
4. Entries after a transfer: poll every 500 ms for up to 15 s until the entry appears. Do not `Thread.sleep(5000)` once: the staleness is not exact, and a poll with a timeout cannot be flaky.

Add the routes to `Api` with `server.createContext("/accounts", ...)`, and split the path yourself: `exchange.getRequestURI().getPath().split("/")`. The constructor now also takes `Accounts`.

### Step 5.4: exit check and commit
Full `mvn test` green, then `git commit -m "feat: account endpoints"`.

---

## Phase 1 exit check (roadmap Phase 1)
- Every case in plan 1's Review Focus has a passing test.
- Concurrency tests passed 50 runs in a row.
- Then experiment E1 (roadmap 1.2). It gets its own walkthrough when you get there.

## When you are stuck
Paste the full error output in the thread, plus the test name. Typical ones:
- `relation "transfers" does not exist`: `DbTest` creates a fresh database on every `mvn test` and runs `schema.sql`, so the table is missing from that file or the file is not under `src/main/resources`.
- Test hangs: a thread is waiting on `start.await()` that is never released, or Docker is stopped.
- `40001` in a test without `TxRunner`: expected in Task 2 only if two things run at once; Task 2 tests are single-threaded, so it means a leftover open transaction (a connection you never closed). Use try-with-resources everywhere.
