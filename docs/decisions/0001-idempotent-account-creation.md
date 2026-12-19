# 0001: Idempotent account creation with `create_key`

Design: D16 (section 13), sections 5, 10 and 11. Folded into the design on Dec 19, 2026 (section 17).

## Context
Plan 1, Task 1 defines `Accounts.create(UUID id, boolean allowNegative)` and an `accounts` table without a creation key. The design (section 10) says account creation is idempotent: a client that retries `POST /accounts` after a lost response must not get a second account. The roadmap (then section 1.2) listed this as a gap to settle in Task 1.

## Decision
- `accounts` has a `create_key` column, `NOT NULL UNIQUE`.
- `UUID Accounts.create(String createKey, boolean allowNegative)` looks the key up first. If it exists, it returns the existing account id. Otherwise it generates the id and inserts the row.
- Also added in Task 1, from the roadmap: `partition_id = floorMod(id.hashCode(), 64)` set at creation, `created_at` columns, and the index on `entries(account_id, created_at)`.

## Alternatives considered
- Keep the plan's `create(UUID id, boolean)`. Simpler, but a retried request cannot be told apart from a new one, and the caller must invent ids.
- Use the account id itself as the key. The same problem, and it ties the key format to the id.

## What this gives up
- Two clients sending the same new key at the same instant can both pass the lookup. The unique constraint makes one insert fail with `23505`. Task 3's retry handles it: the retry finds the key and returns the existing id. Until then this race is open.
- The plan's test line changes from `accounts.create(id, false)` to `UUID id = accounts.create(key, false)`.

## Test image
`DbTest` uses `cockroachdb/cockroach:latest-v26.2`, a rolling tag within the 26.2 series. It is not an exact patch version. Pin an exact `vXX.Y.Z` before running the 50-run concurrency checks in Task 3, so results are reproducible.
