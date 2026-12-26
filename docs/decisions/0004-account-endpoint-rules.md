# 0004: Rules for the account endpoints (D19)

Date: Dec 23, 2026. Decided by Tudor at the start of plan 1, Task 5.

## Context
Design section 11 did not say what a read of an unknown account answers, what a wrong HTTP method or a bad URL answers, or how many rows `GET /accounts/{id}/entries` returns.

## Decision
- A read of an account that does not exist answers 404, for the balance and for the history.
- A wrong method on a known path answers 405.
- `limit` defaults to 50 and may be 1 to 200. Any other value answers 400.
- An account id in the URL that is not a UUID answers 400, like a bad UUID in a transfer. An unknown path under `/accounts` answers 404.

The full rules are in design section 11, "Rules for the account endpoints".

## Alternatives considered
- **Empty history (200 and `[]`) for an unknown account.** One query less. The client cannot tell a wrong id from an account with no transfers.
- **Lower a too large `limit` to 200 without an error.** Friendlier. The client may believe it has the whole history.
- **No maximum.** Simplest. One request could read a very large history and hold a connection for a long time.

## What it gives up
The history needs a second, strong read to check that the account exists.
