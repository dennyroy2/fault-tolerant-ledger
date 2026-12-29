# v1 failure catalogue

Results of running the crash harness against the deliberately naive v1 ledger
(Phase 2, Step 16). Every number below comes from the CSVs in this folder:

| Folder | What it isolates |
|---|---|
| [`v1-concurrency-only/`](v1-concurrency-only/runs.csv) | Concurrency alone: 20 clients, 10 accounts, 5% duplicate sends, **no kills** |
| [`v1-crash/`](v1-crash/runs.csv) | Concurrency **and** crashes: same load, both services SIGKILLed every 4–10 s |
| [`v1-crash-isolated/`](v1-crash-isolated/runs.csv) | Crashes with contention mostly removed: 10 clients, **1,000 accounts**, **no duplicate sends**, kills every 2–5 s |

Each run: reset the stack, create the accounts, 30 s of load with the seeded
kill schedule, bring everything back, wait for the notification consumer to
catch up, read every Kafka event, check all seven invariants.

## Totals (25 runs, 184 kills, 131,691 payments)

| Experiment | Runs | Kills | Payments | Runs with any violation | Money created/destroyed | Requests applied twice+ | Acked but missing | Balances ≠ history | Overdrafts | Missing events | Duplicate notifications |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| v1-concurrency-only | 5 | 0 | 38,830 | 5/5 | +$13,349.62 | 2,008 | 0 | 50 | 5 | 0 | 0 |
| v1-crash | 10 | 64 | 25,363 | 10/10 | +$13,835.18 | 1,503 | 0 | 100 | 5 | 15 | 0 |
| v1-crash-isolated | 10 | 120 | 67,498 | 10/10 | +$726.59 | 81 | 0 | 188 | 0 | 119 | 8 |

Runs in which each invariant was violated:

| Experiment | 1. conservation | 2. exactly-once | 3. balanced entries | 4. balances match history | 5. no overdrafts | 6. events match payments | 7. no duplicate side effects |
|---|---:|---:|---:|---:|---:|---:|---:|
| v1-concurrency-only | 5/5 | 5/5 | 0/5 | 5/5 | 4/5 | 0/5 | 0/5 |
| v1-crash | 10/10 | 10/10 | 0/10 | 10/10 | 5/10 | 6/10 | 6/10 |
| v1-crash-isolated | 10/10 | 10/10 | 0/10 | 10/10 | 0/10 | 10/10 | 10/10 |

Most invariant 7 violations are *missing* notifications that follow directly
from missing events (F4). Only 8 are true duplicates (F5).

---

## F1. Lost updates create and destroy money (invariants 1 and 4)

**Seen in:** 25/25 runs. +$13,349.62 with no crashes at all.

**Root cause.** `PaymentService.applyInDatabase` reads both balances with a
plain `SELECT`, computes the new values in Java, and writes them back with
`UPDATE accounts SET balance = :absoluteValue`. Under PostgreSQL's default
READ COMMITTED isolation, two transactions touching the same account can both
read the same old balance. The second `UPDATE` waits for the first to commit,
then overwrites it with a value computed from the stale read, and the first
transaction's change disappears. The ledger lines are only ever *inserted*,
so they still record both payments. That's why every account's stored
balance drifts away from its history (invariant 4, 338 account mismatches),
and why the total no longer matches the opening balances (invariant 1). A
lost debit creates money and a lost credit destroys it. Here lost debits
dominated, but seed 201 ended −$48.78. Even with 1,000 accounts and 10
clients, occasional collisions still cost +$726.59 over 10 runs.

**Fix:** Step 18, row locks (`SELECT ... FOR UPDATE` in a consistent order) or
a conditional relative update (`SET balance = balance - :amt WHERE balance >= :amt`).

## F2. Overdrafts hidden by inflated balances (invariant 5)

**Seen in:** 9/25 runs, 10 accounts.

**Root cause.** It's the same lost update as F1, viewed from the other side. When
debits are lost, the *stored* balance is higher than the account really has,
so the funds check (`from.balance() < amount`) keeps passing. The account's
ledger history goes negative (e.g. stored 108,178 vs history −2,491) while
the stored number never does. It can't, because every new balance is
computed from a read value that already passed the check. Nothing in the
schema stops it either: there's no `CHECK (balance >= 0)` (D12).

**Fix:** Step 18 (locking makes the check and the write atomic), plus a
`CHECK (balance >= 0)` constraint as a safety net.

## F3. Requests applied more than once (invariant 2)

**Seen in:** 25/25 runs. 3,592 requests charged two or more times (up to 7×).

Three separate causes, all with the same underlying flaw: `request_id` is
stored but never checked or constrained.

1. **Deliberate duplicate sends** (the 5% "double click" in the concurrency
   experiments) are both applied.
2. **Retry after a crash.** The payment commits, the ledger is killed before
   the HTTP response goes out, and the client can only retry. Example from
   seed 209: payment 3619 committed 1 ms before the SIGKILL. The client's
   retries got 201 for payment **4267**, 3.6 s later, for the same request.
3. **Retry after a client timeout, with no crash at all.** The client gives up
   after 2 s, but the original request is still queued on the server (waiting
   for a connection or a lock, see F6) and commits later. Seed 209, request
   `s209-c0-443`: payments 4636 and 4711, 0.18 s apart. This is why the
   isolated experiment, with **zero** deliberate duplicates, still
   double-charged 81 requests.

No acknowledged payment was ever missing (0 across all runs): v1 only
returns 201 after the commit, and that part is correct.

**Fix:** Step 19, unique request ID plus a stored response, and a repeat
returns the stored result.

## F4. Lost events after a crash (invariant 6, and missing notifications in 7)

**Seen in:** 16/20 crash runs, 134 committed payments with no event. 0 in no-crash runs.

**Root cause.** The event is published *after* the transaction commits, and
`KafkaTemplate.send()` is fire-and-forget: it puts the message in an
in-memory buffer and returns. A SIGKILL between the commit and the broker's
acknowledgement loses the buffered messages, while the payments they describe
are already permanent. The evidence lines up with the kill schedule: in seed
209 the missing events come in tight clusters (2 to 9 payments within ≤7 ms)
at 7.32, 11.14, 20.54, 24.52 and 29.30 s, and the ledger was killed at 7.302,
11.119, 20.504, 24.501 and 29.285 s. Each cluster is followed by a 3 to 9 s
gap with no payments while the service was dead and restarting. The
notification service never hears about these payments, so they also show up
as "committed but never notified" under invariant 7.

No phantom events (0): because publishing happens after the commit, an
event is never sent for a rolled-back payment. Any fix must keep that
property.

**Fix:** Step 20, transactional outbox. Write the event row in the *same*
transaction, and have a relay publish it and mark it sent after Kafka confirms.

## F5. Duplicate notifications after a consumer crash (invariant 7)

**Seen in:** 8 duplicates in the isolated experiment (notification service
killed about 6 times per run).

**Root cause.** Spring Kafka commits the consumer's offset *after* the listener
returns. If the notification service is SIGKILLed after
`INSERT INTO notifications` but before the offset commit, Kafka redelivers
the event to the restarted consumer and it's inserted again. There's no
unique `event_id` (D12). The window is only milliseconds wide, so it's rare,
but every crash is a chance. Once Step 20 lets the *producer* publish
twice, it will get more common.

**Fix:** Step 21, idempotent consumer. Record processed event IDs (unique
constraint) in the same transaction as the notification, and skip repeats.

## F6. Deadlocks and retry storms (availability, not an invariant)

**Seen in:** every concurrent run (23 `deadlock detected` errors in a 10 s,
50-client test).

**Root cause.** Payment A→B updates A then B, and B→A updates B then A. Each
holds the row lock the other needs. PostgreSQL only runs deadlock detection
after `deadlock_timeout` (1 s), then aborts one transaction, and the client
gets a 500. Meanwhile those transactions hold 2 of the pool's 10 connections,
so other requests queue, clients time out after 2 s and retry, and that adds
load and causes F3.3. At 200 clients it becomes a retry storm: 231 payments
attempted, 6,212 timeouts, 207 gave up after 30 attempts.

**Fix:** Step 18, always lock the two accounts in a consistent order (lower ID
first), so a cycle can't form.

---

## What v1 got right (and v2 must not break)

| Property | Result | Why |
|---|---|---|
| Invariant 3, every payment has two lines summing to 0 | 0/25 runs violated | The payment and both lines are in one transaction. A crash rolls back all of them. |
| No acknowledged payment missing | 0 | 201 is returned only after the commit. |
| No phantom events or notifications | 0 | Events are published only after the commit. |

## Replaying a run

The kill schedule is a pure function of the seed (`python -m harness schedule --seed N`),
so any run can be replayed with the same kills:

```bash
cd harness
.venv/bin/python -m harness crash --seed 209 --concurrency 10 --duration 30 \
    --accounts 1000 --duplicate-rate 0 --min-gap 2 --max-gap 5 --min-down 0.5 --max-down 2
```

The load's exact timing varies between replays (thread scheduling, JVM
warm-up), so the counts differ a little, but the same kinds of failure
happen at the same kill times.

## Known limitations of these measurements

- Kafka itself is never killed, and it has no persistent volume in Compose,
  so recreating the Kafka *container* (not part of any run) loses topic data.
- Invariant 5 compares final balances (stored and history). It doesn't replay
  history in commit order, so a transient overdraft that recovered before the
  end of the run isn't counted.
- The rarer crash failures (F4, F5) depend on a kill landing inside a
  millisecond-wide window, so their counts are noisy between runs. The
  *presence* of each failure is what's reproducible.
