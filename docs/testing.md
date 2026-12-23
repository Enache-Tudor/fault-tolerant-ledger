# Testing and debugging

How to run the tests, what they prove, and where to look when something fails.

<a id="run"></a>

## Run the tests

Docker must be running. Testcontainers starts one CockroachDB for the whole run
and removes it at the end.

Run everything:

```shell
mvn test
```

Run one class, or one test:

```shell
mvn -Dtest=TransferServiceTest test
mvn -Dtest='TransferServiceTest#appliesOnce' test
```

GitHub Actions runs `mvn -B verify` on every push and pull request.

<a id="repeat"></a>

### Repeat the concurrency tests

A race can hide for many runs, so the concurrency tests must pass 50 times in a
row before a task is done. This loop stops at the first failure:

```shell
for i in $(seq 50); do
  mvn -q -Dtest=ConcurrencyTest test || { echo "failed on run $i"; break; }
done
```

<a id="coverage"></a>

## What the tests prove

All tests are in [`src/test/java/ro/ase/ledger`](/src/test/java/ro/ase/ledger).

*   `AccountsTest`: a new account has balance 0, and one create key gives one
    account.
*   `TransferServiceTest`: a repeated key moves money once, a rejected transfer
    changes no balance, and bad input is refused.
*   `TxRunnerTest`: which errors are retried, how many times, and that the first
    error is kept if the rollback also fails.
*   `ConcurrencyTest`: 20 threads with the same key move money once, and
    opposite transfers all finish with the total unchanged.
*   `ApiTest`: every HTTP status that the server can answer today.
*   `SmokeTest`: the build itself works.

<a id="faults"></a>

### Faults the tests create

*   **Unknown commit result.** `LyingCommitDataSource` lets one commit succeed,
    then reports `40003` as if the answer was lost. The test checks that the
    retry finds the stored result.
*   **A database that always fails.** `ApiTest` uses a fake `DataSource` that
    throws on every call, to get `503` and `500`.

<a id="new-test"></a>

## Write a new test

If the test needs the database, extend `DbTest` and use its `ds` field. All
tests share the same database and nothing is cleaned between them, so use
`UUID.randomUUID().toString()` for every key.

<a id="debug"></a>

## Find the cause of a failure

*   **Every database test fails at once.** Docker is probably not running. Check
    with `docker ps`.
*   **One test fails.** The full error is in `target/surefire-reports/`, in the
    `.txt` file of the test class.
*   **The API answers `500`.** The client sees only `internal error`. The full
    exception is in the terminal where the ledger runs, after
    `transfer failed`.
*   **The API answers `503`.** Every attempt failed. The server does not log
    this case. Check that the database runs, then look for many transfers on
    the same account.
*   **Transfers are correct but slow.** Look for hidden retries, because
    `TxRunner` does not log them. A deadlock once looked like this: see
    [decision 0002](decisions/0002-lock-order.md).
