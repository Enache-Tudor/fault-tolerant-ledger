# 0002: Update balances in account id order

Design: D17 (section 13), section 7. Added to the design on Dec 23, 2026 (section 17).

## Context
Section 7 says a transfer updates two balances, but gave no order. The first version updated the source, then the destination. An `UPDATE` holds its row lock until the transaction ends, so two opposite transfers could each hold one row and wait for the other:

- A to B holds A and waits for B.
- B to A holds B and waits for A.

CockroachDB breaks this deadlock by aborting one transaction with `40001`, the same SQLState as an ordinary conflict. `TxRunner` retries it, so money stayed correct and the only symptom was time.

## Decision
`TransferService` updates the row with the smaller account id first (`UUID.compareTo`), whatever the direction of the money.

## Evidence
`ConcurrencyTest.oppositeDirections`: 100 transfers of 1, 50 each way, 20 threads, one CockroachDB v26.2.15 node.

| Environment | Order | Time | Deadlock aborts |
| --- | --- | --- | --- |
| Tudor's Mac, Docker, 1 run each | source first | 311.6 s | not counted |
| Tudor's Mac, Docker, 1 run each | id order | 1.7 s | not counted |
| Linux container, in-memory store, 2 runs each | source first | 9.2 s and 14.4 s | 54 and 110 |
| Linux container, in-memory store, 2 runs each | id order | 2.4 s and 2.3 s | 0 and 0 |

These are single test runs, not benchmarks.

## Alternatives considered
- Source first, then destination. Reads naturally, but deadlocks as shown.
- `SELECT ... FOR UPDATE` on both rows in id order. Also free of deadlocks and with far fewer conflicts (0.8 s and 0.9 s in the Linux container), but section 5 has owners read with a plain `SELECT`, and `FOR UPDATE` belongs to the no-owner baseline (section 15).
- Leave it to the database. Money stays correct, but throughput collapses.

## What this gives up
- The order is a rule that every later code path updating several balances must follow, including batching (section 5).
- Ordinary `40001` conflicts on a hot account remain. In one of the two Linux runs with id order, a transfer still used up its 10 attempts, so clients must still retry with the same key.
