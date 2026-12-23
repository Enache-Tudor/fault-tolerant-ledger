# Code tour

A map of the code for someone about to change it: which class does what, how one
transfer runs, and what each public method promises. The reasons behind the
rules are in the [design](design-fault-tolerant-ledger.md).

<a id="classes"></a>

## Classes

All code is in [`ro.ase.ledger`](/src/main/java/ro/ase/ledger). Each layer calls
only the one below it.

```text
Main                         reads settings, connects the parts, starts the server
  Api                        HTTP: checks the request, picks the status code
    TransferService          the rules of a transfer
      TxRunner               one transaction, retried when that is safe
        CockroachDB
```

*   `Accounts` creates accounts and reads balances. It sits beside
    `TransferService` and also uses `TxRunner`. Only tests call it today.
*   `Db` creates the tables from
    [`schema.sql`](/src/main/resources/schema.sql). It runs at every start, so
    every statement there must be safe to repeat.
*   `SqlWork` is the piece of code that you hand to `TxRunner`.
*   `TransferResult` is the answer of a transfer: `APPLIED` or
    `INSUFFICIENT_FUNDS`.

<a id="settings"></a>

## Settings

`Main` reads three environment variables. If one is missing, it stops with
`missing environment variable <name>`.

Variable    | Meaning
----------- | ---------------------------------------------
`DB_URL`    | JDBC address of CockroachDB, including the user
`API_TOKEN` | Token that every request must carry
`PORT`      | Port of the HTTP server. `0` picks a free one

<a id="transfer-path"></a>

## The path of a transfer

1.  `Api` checks the token, the key and the body. A bad request stops here and
    never reaches the database.
2.  `TransferService` rejects an amount that is not above zero and a transfer
    from an account to itself.
3.  `TxRunner` opens a transaction. Steps 4 to 7 run inside it.
4.  Look up the idempotency key. If it is known, return the stored result, or
    fail if the payload differs. This handles **a client that sends again
    because the answer was lost**.
5.  Read both accounts. If one does not exist, fail and store nothing.
6.  If there is not enough money, store the transfer as `INSUFFICIENT_FUNDS` and
    stop.
7.  Store the transfer and its two entries, then update the two balances, the
    smaller account id first. The fixed order handles **two opposite transfers
    that wait for each other** (see
    [decision 0002](decisions/0002-lock-order.md)).
8.  Commit. The key, the entries and the balances are saved together or not at
    all. This handles **a crash in the middle of a transfer**.

If a step fails with a passing database error, `TxRunner` rolls back, waits and
starts again from step 3. Step 4 makes this safe even after **a commit whose
result is unknown**: if the first try was saved, the second one finds the key.

<a id="tables"></a>

## Tables

*   `accounts`: one row per account, with its current balance.
*   `transfers`: one row per idempotency key, including rejected transfers.
*   `entries`: two rows per applied transfer, `-amount` and `+amount`.

The columns are in [`schema.sql`](/src/main/resources/schema.sql) and their
meaning is in the [table notes](design-fault-tolerant-ledger.md#table-notes) of
the design. `accounts.partition_id` is filled in but not used yet.

The links between tables are not foreign keys, so the database does not check
them. `TransferService` checks that both accounts exist.

<a id="contracts"></a>

## Method contracts

### TransferService.transfer

`TransferResult transfer(String key, UUID from, UUID to, long amount)`

Moves `amount` once for each `key`. Calling it again with the same arguments
returns the first result. It throws:

*   `IllegalArgumentException`: blank key, amount not above zero, or `from`
    equals `to`.
*   `UnknownAccountException`: an account does not exist. The key stays free.
*   `KeyConflictException`: the key was used with other arguments.
*   `RetryExhaustedException`: every attempt failed. Call again with the same
    key.
*   `SQLException`: a database error that a retry cannot fix.

### Accounts.create

`UUID create(String createKey, boolean allowNegatives)`

Creates an account with balance 0 and returns its id. Calling it again with the
same arguments returns the same id. If the key was used with another
`allowNegatives`, it throws `KeyConflictException`.

### TxRunner.run

`<T> T run(SqlWork<T> work)`

Runs `work` in one transaction, commits, and returns its result. Three rules for
the code you pass in:

*   **It can run more than once**, so do nothing in it that a rollback cannot
    undo, such as sending an HTTP request.
*   **Look up the key first** if it writes. A retry can follow a commit that
    worked.
*   **Do not commit, roll back or close the connection.** `TxRunner` does it.

It retries SQLState `40001`, `40003`, `23505` and all of class `08` (connection
errors). Everything else is thrown at once. The meaning of each code is in
[Database errors and retries][retries] in the design.

Before retry number *n* it waits a random time between 0 and 10 × 2^(*n*-1) ms,
never more than 1 second. The random part keeps transfers that collided from
colliding again. After the last attempt, 10 in `Main`, it throws
`RetryExhaustedException`.

[retries]: design-fault-tolerant-ledger.md#database-errors-and-retries

<a id="libraries"></a>

## Libraries

*   PostgreSQL JDBC driver: CockroachDB speaks the PostgreSQL protocol.
*   Jackson: reads and writes JSON, which the JDK cannot do.
*   JUnit 5 and Testcontainers, for tests only.

The HTTP server is the one in the JDK. Versions are in [`pom.xml`](/pom.xml).
