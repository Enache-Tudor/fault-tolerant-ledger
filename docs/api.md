# API reference

How to call the ledger over HTTP. Today it has one endpoint, `POST /transfers`,
which moves money from one account to another. To start the ledger on your
machine, follow the
[quick start](/README.md#quick-start).

<a id="post-transfers"></a>

## POST /transfers

### Transfer request

Header            | Value
----------------- | ------------------------------------------------------
`Authorization`   | `Bearer <token>`, with the token the server started with
`Idempotency-Key` | A new text of your choice for each payment, such as a UUID

Keys that start with `sys:` are reserved and are rejected.

The body is a JSON object. All three fields are required.

Field    | Type         | Meaning
-------- | ------------ | -----------------------------------------------
`from`   | UUID string  | Account that pays
`to`     | UUID string  | Account that receives, different from `from`
`amount` | Whole number | Money in bani, above zero. `1050` is 10.50 lei

Send `amount` as a number: `100` is valid, `"100"` and `1.5` are not.

```shell
curl -i http://localhost:8081/transfers \
  -H 'Authorization: Bearer dev-token' \
  -H 'Idempotency-Key: demo-1' \
  -d '{"from":"00000000-0000-4000-8000-000000000001",
       "to":"00000000-0000-4000-8000-000000000002",
       "amount":100}'
```

### Transfer response

There are three kinds of answer. All are JSON.

*   **The money moved.** Status `200`:

    ```json
    {"status":"APPLIED"}
    ```

*   **The paying account does not have enough money.** Status `422`. Nothing
    moved. This answer is final for its key, even if the account gets money
    later. To try the payment again, use a new key.

    ```json
    {"status":"INSUFFICIENT_FUNDS"}
    ```

*   **The request failed.** Any other status, with the reason:

    ```json
    {"error":"key has been used with another payload: demo-1"}
    ```

The design lists every status code:

*   [What each status means and what to do][responses]
*   [The exact error texts, in the order of the checks][errors]

In code, decide by the status. The error text is for people and may change.

[responses]: design-fault-tolerant-ledger.md#responses-for-post-transfers
[errors]: design-fault-tolerant-ledger.md#error-codes-and-texts-d18

<a id="retry"></a>

## Retry safely

If you get no answer, a `500` or a `503`, you cannot know whether the money
moved. Send the same request again **with the same key**. If the first one
worked, you get its stored result and the money does not move again.

A `503` carries a `Retry-After` header with the number of seconds to wait.

If you use a new key instead, the ledger sees a new payment, and the money can
move twice.
