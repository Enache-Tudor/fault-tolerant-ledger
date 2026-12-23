# 0003: JSON error body and 500 for unexpected errors (D18)

Date: Dec 23, 2026. Decided by Tudor during plan 1, Task 4.

## Context
Design section 11 listed the error statuses of `POST /transfers` but not what body they carry. It also had no rule for an unexpected error, such as a database error that must not be retried.

## Decision
- Every error answer has the body `{"error":"<text>"}`.
- An unexpected error answers 500 with the text `internal error`. The full exception goes to the server log.

The codes and texts are in design section 11, "Error codes and texts".

## Alternatives considered
- **500 with an empty body, and empty bodies for all errors.** Less code. The client sees only a number.
- **No rule: let the connection drop.** No code at all. The client cannot tell a bug in the server from a broken network.

## What it gives up
A bit more code and tests. The texts in the design and in the code must be kept the same.
