# fault-tolerant-ledger

A ledger that moves money between accounts correctly, even when a client
retries, a database transaction conflicts, or the answer to a commit is lost.
It is a bachelor thesis project at ASE Bucharest.

## Project status

**In development, not for production use.** Working today:

*   Accounts and double-entry transfers, stored in CockroachDB.
*   Idempotent transfers: a request sent twice moves the money once.
*   Automatic retries of serialization conflicts, duplicate keys, lost
    connections and unknown commit results.
*   One HTTP endpoint, `POST /transfers`.

Not built yet: the HTTP endpoints for accounts, and everything that runs more
than one worker (coordinator, leases, failover). The
[roadmap](docs/plan-build-roadmap.md) has the order.

## Quick start

You need JDK 25, Maven, Docker and `curl`.

1.  Start a database. This one is for local use only: it has no password.

    ```shell
    docker run -d --name ledger-db -p 26257:26257 \
      cockroachdb/cockroach:v26.2.15 start-single-node --insecure
    ```

2.  From the repository root, start the ledger. It creates its tables, then
    prints `listening on port 8081`. Leave it running. If it cannot connect,
    the database is still starting: wait a few seconds and run it again.

    ```shell
    export DB_URL='jdbc:postgresql://localhost:26257/defaultdb?user=root&sslmode=disable'
    export API_TOKEN='dev-token'
    export PORT=8081
    mvn -q compile exec:java -Dexec.mainClass=ro.ase.ledger.Main
    ```

3.  In a second terminal, add two accounts. There is no endpoint for this yet,
    so use SQL. The first account may go below zero, so it can fund the other.

    ```shell
    docker exec ledger-db ./cockroach sql --insecure -e "
      INSERT INTO accounts (id, create_key, partition_id, allow_negative) VALUES
        ('00000000-0000-4000-8000-000000000001', 'demo-bank', 1, true),
        ('00000000-0000-4000-8000-000000000002', 'demo-alice', 2, false);"
    ```

4.  Move 100 bani from the first account to the second:

    ```shell
    curl -i http://localhost:8081/transfers \
      -H 'Authorization: Bearer dev-token' \
      -H 'Idempotency-Key: demo-1' \
      -d '{"from":"00000000-0000-4000-8000-000000000001",
           "to":"00000000-0000-4000-8000-000000000002",
           "amount":100}'
    ```

    The answer is `200` with `{"status":"APPLIED"}`. Send the same command
    again: the answer is the same, and the money does not move twice.

5.  Check the balances. They are `-100` and `100`, however many times you sent
    the command.

    ```shell
    docker exec ledger-db ./cockroach sql --insecure \
      -e "SELECT id, balance FROM accounts ORDER BY id;"
    ```

To clean up, stop the ledger with Ctrl+C and remove the database with its data:

```shell
docker rm -f ledger-db
```

## Run the tests

Docker must be running. The tests start their own database.

```shell
mvn test
```

See [Testing and debugging](docs/testing.md) for single tests and failures.

## Documentation

*   [API reference](docs/api.md): how to call the ledger over HTTP.
*   [Code tour](docs/code-tour.md): the classes, the tables and the path of one
    transfer. Start here to change the code.
*   [Testing and debugging](docs/testing.md): what each test proves and where to
    look when something fails.
*   [Design](docs/design-fault-tolerant-ledger.md): the approved design and the
    single source of truth. It also covers parts that are not built yet.
*   [Decision records](docs/decisions/README.md): why each choice was made.

If you change behavior, change its documentation in the same commit.

## Contact

[Tudor Enache](https://github.com/Enache-Tudor) maintains this project. Report
problems in the
[issue tracker](https://github.com/Enache-Tudor/fault-tolerant-ledger/issues).
