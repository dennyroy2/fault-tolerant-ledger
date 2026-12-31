# Crash harness results

How the harness works, what broke in v1, how each v2 fix changed the numbers, and the final 200-run campaign. The headline numbers are in the [README](../README.md).

## How the harness works

Each run ([`harness/`](../harness/), Python):

1. **Reset.** Stop the services, empty every table, delete and recreate the
   Kafka topic and the consumer group's offsets, then start the services again.
2. **Load** ([`loadgen.py`](../harness/harness/loadgen.py)). N concurrent
   clients send payments between a pool of accounts. Some send the same
   request ID twice at once. On a timeout or error they **retry with the same
   request ID**, like real clients that can't know whether the first attempt
   worked. Every 201 is logged as an acknowledgement.
3. **Faults** ([`faults.py`](../harness/harness/faults.py)). At the same time,
   both services are `SIGKILL`ed and restarted on a schedule computed from the
   **seed**, so any failing run can be replayed with the same kills.
4. **Recover and check.** Restart everything, wait until the notification
   consumer has caught up, read every Kafka event, and check the seven
   invariants against PostgreSQL. Each violation is reported with the
   invariant, the records and the amount.
5. **Record.** One CSV row per run, plus a JSON file with every violation
   ([`harness/results/`](../harness/results/)).

The checker itself is tested: [`test_checker.py`](../harness/tests/test_checker.py)
corrupts data in each way (edits a balance, deletes a ledger line, duplicates
a notification, drops an event…) and asserts the right invariant catches it.

## v1 results: what broke and why

**25 runs, 184 kills, 131,691 payments. Every run violated at least one invariant.**

| Experiment | Runs | Kills | Money created | Requests charged twice+ | Balances ≠ history | Overdrafts | Lost events | Duplicate notifications |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Concurrency only (20 clients, 10 accounts, no kills) | 5 | 0 | **+$13,349.62** | 2,008 | 50 | 5 | 0 | 0 |
| Concurrency + crashes | 10 | 64 | **+$13,835.18** | 1,503 | 100 | 5 | 15 | 0 |
| Crashes, contention removed (1,000 accounts, no duplicate sends) | 10 | 120 | +$726.59 | 81 | 188 | 0 | **119** | **8** |

The three experiments separate the causes. Concurrency alone produces most of
the money errors. Crashes are what lose events and duplicate notifications.

| # | Failure | Invariants | Root cause | Fixed in |
|---|---|---|---|---|
| F1 | **Lost updates create and destroy money** | 1, 4 | Balances are read with a plain `SELECT` and written back as absolute values (`SET balance = :computed`). Two concurrent payments read the same old balance, and the second write erases the first. The ledger lines record both, so balance and history disagree. | Step 18: row locks |
| F2 | **Overdrafts hidden by inflated balances** | 5 | Same race. Lost debits leave the stored balance too high, so the funds check keeps passing while the account's real history goes negative (stored 108,178 vs history −2,491). | Step 18 + `CHECK (balance >= 0)` |
| F3 | **Requests charged more than once (up to 7×)** | 2 | `request_id` is never checked. Duplicates are applied twice, and so are retries after a crash ate the response or after a client timeout while the original was still queued, **even with zero deliberate duplicates**. | Step 19: idempotency keys |
| F4 | **Lost events** | 6, 7 | The event is sent fire-and-forget *after* the commit. A kill in between loses it, and the missing-event clusters line up with the kill timestamps (within a few tens of ms). | Step 20: transactional outbox |
| F5 | **Duplicate notifications** | 7 | The consumer's offset is committed after the insert. A kill in between means Kafka redelivers the event and it's stored twice. | Step 21: idempotent consumer |
| F6 | **Deadlocks and retry storms** | (availability) | A→B and B→A lock the two rows in opposite orders. PostgreSQL needs 1 s to detect it. At 200 clients the timeouts turn into a retry storm (207 of 231 payments gave up). | Step 18: consistent lock order |

**What v1 got right:** no payment ever had unbalanced lines (one transaction
per payment), no acknowledged payment was missing (201 only after commit),
and no event was ever sent for an uncommitted payment. The fixes must keep
all three.

The full evidence for each failure, including specific payment IDs and timings,
is in the **[v1 failure catalogue](../harness/results/V1-FAILURES.md)**.

## v2 progress: rerunning the same experiments after each fix

Same seeds, same load, same kill schedules as the v1 runs above.

| After | Experiment | Runs | Payments | Money created | Charged twice+ | Balances ≠ history | Overdrafts | Lost events | Duplicate notifications | Client retries |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| v1 | Concurrency only | 5 | 38,830 | +$13,349.62 | 2,008 | 50 | 5 | 0 | 0 | 697 |
| **Step 18** (row locks) | Concurrency only | 5 | **124,388** | **$0.00** | 5,852 | **0** | **0** | 0 | 0 | **0** |
| **Step 19** (+ idempotency keys) | Concurrency only | 5 | 111,935 | $0.00 | **0** | 0 | 0 | 0 | 0 | 0 |
| **Step 20** (+ outbox) | Concurrency only | 5 | 112,566 | $0.00 | 0 | 0 | 0 | 0 | 0 | 0 |
| **Step 21** (+ idempotent consumer) | Concurrency only | 5 | 112,507 | $0.00 | 0 | 0 | 0 | 0 | 0 | 0 |
| v1 | Concurrency + crashes | 10 | 25,363 | +$13,835.18 | 1,503 | 100 | 5 | 15 | 0 | 4,659 |
| **Step 18** (row locks) | Concurrency + crashes | 10 | **112,289** | **$0.00** | 5,421 | **0** | **0** | 77 | 521 | 3,776 |
| **Step 19** (+ idempotency keys) | Concurrency + crashes | 10 | 96,620 | $0.00 | **0** | 0 | 0 | 58 | 634 | 3,824 |
| **Step 20** (+ outbox) | Concurrency + crashes | 10 | 93,255 | $0.00 | 0 | 0 | 0 | **0** | 118 | 3,933 |
| **Step 21** (+ idempotent consumer) | Concurrency + crashes | 10 | 100,425 | $0.00 | 0 | 0 | 0 | 0 | **0** | 3,864 |
| v1 | Crashes, contention removed | 10 | 67,498 | +$726.59 | 81 | 188 | 0 | 119 | 8 | |
| **Step 19** (+ idempotency keys) | Crashes, contention removed | 10 | 58,372 | $0.00 | **0** | 0 | 0 | 114 | 41 | 3,040 |
| **Step 20** (+ outbox) | Crashes, contention removed | 10 | 64,761 | $0.00 | 0 | 0 | 0 | **0** | 403 | 3,030 |
| **Step 21** (+ idempotent consumer) | Crashes, contention removed | 10 | 62,242 | $0.00 | 0 | 0 | 0 | 0 | **0** | 3,050 |

**Step 18** ([D15](decisions.md)): both accounts are locked with
`SELECT ... FOR UPDATE`, lower id first, before the funds check, and V3 adds
`CHECK (balance >= 0)`. Invariants 1, 4 and 5 now hold in all 15 runs.
Deadlocks are gone, so the no-crash runs needed zero retries and throughput
went up about 3.2×. The failures that remain are the ones Steps 19–21 target.
There are *more* of them in absolute numbers only because about 4× as many
payments went through, so more duplicates were sent and more payments were in
flight at each kill.

**Step 19** ([D16](decisions.md)): `(client, requestId)` is claimed
in the payment transaction, and repeats get the stored response. **No request
was charged twice in 25 runs**, including the thousands of retries after
crashes and timeouts. The no-crash experiment is now **clean on all seven
invariants**. What's left is crash-only: lost events (F4) and duplicate
notifications (F5). Duplicate notifications are frequent because Spring Kafka
commits offsets per poll *batch*, so a kill mid-batch redelivers everything
that batch had already handled.

**Step 20** ([D17](decisions.md)): the event is written to an outbox
table in the payment transaction, and a relay publishes it after commit.
**No event was lost in 25 runs** (v1: 134), and there were still no phantom
events. As designed, the relay is at-least-once: in 2 runs a kill landed after
Kafka's ack but before the batch was marked sent, so 51 events were sent twice.
Every copy had the same `eventId`. Those copies are what Step 21's consumer
deduplicates.

**Step 21** ([D18](decisions.md)): the consumer records each `eventId`
in the same transaction as the notification and skips repeats. **0 duplicate
notifications in 25 runs** (Step 20: 521). It skipped 1,164 redeliveries in
the last campaign alone. **All seven invariants held in all 25 runs** under
the current definition ([D19](decisions.md)). Two isolated runs had
75 resent Kafka copies, all deduplicated (0 duplicate notifications). Those
two runs were measured with the older, copy-counting checker, so the CSV
marks them as invariant 6 violations.

## v2 final results: v1 next to v2

**200 runs, 859 kills, 1,018,859 payments. No run violated any invariant.**

| | v1 | v2 |
|---|---:|---:|
| Crash runs | 20 | **200** |
| Kills (ledger + notification service) | 184 | **859** |
| Payments committed | 92,861 | **1,018,859** |
| Runs with any violation | 20/20 | **0/200** |
| Money created or destroyed | +$14,561.77 | **$0.00** |
| Requests charged twice+ | 1,584 | **0** |
| Acknowledged payments missing | 0 | **0** |
| Balances ≠ history | 288 | **0** |
| Overdrafts | 5 | **0** |
| Lost events | 134 | **0** |
| Duplicate notifications | 8 | **0** |
| Clients that gave up (30 attempts) | 0 | **0** |

(v1 column: the two crash experiments above, `v1-crash` + `v1-crash-isolated`.
The no-crash v1 experiment is left out because v2's final run only did crash
experiments.)

| Experiment | Runs | Seeds | Kills | Payments | Runs with any violation | Client retries | Duplicate deliveries (deduplicated) |
|---|---:|---|---:|---:|---:|---:|---:|
| Concurrency + crashes (20 clients, 10 accounts, 5% duplicate sends, kills every 4–10 s) | 100 | 1000–1099 | 266 | 580,330 | **0/100** | 16,246 | 31 (2 runs) |
| Crashes, contention removed (10 clients, 1,000 accounts, kills every 2–5 s) | 100 | 2000–2099 | 593 | 438,529 | **0/100** | 14,772 | 398 (9 runs) |

Each of the seven invariants was violated in **0/200** runs. There were no
phantom events or notifications, and no two events claimed the same payment
with different `eventId`s.

**Duplicate deliveries are expected and harmless.** The outbox relay is
at-least-once (D17): if the ledger is killed after Kafka acknowledges a batch
but before the batch is marked sent, the restarted relay sends it again with
the same `eventId`s. That happened in 11 of 200 runs (429 copies). The
consumer skipped every one (D18), so no notification was duplicated.
Invariant 6 counts distinct events, not copies (D19).

**About the scale.** The roadmap asked for thousands of runs. This is 200
runs of 15 s of load each (v1's runs were 30 s), about 1.8 hours in total on
a laptop. That's 10× v1's crash runs and 11× its payments. Step 23 adds a
shorter version every night in CI, which will add more runs over time.

Raw data: [`v2-final-crash/runs.csv`](../harness/results/v2-final-crash/runs.csv),
[`v2-final-crash-isolated/runs.csv`](../harness/results/v2-final-crash-isolated/runs.csv),
plus one JSON per run with the kill schedule and every checker result.

### Nightly crash run in CI

[`nightly-crash.yml`](../.github/workflows/nightly-crash.yml) runs a short
version of the Step 22 campaign on a GitHub runner every night at 03:17 UTC,
and whenever the services, the harness or `docker-compose.yml` change on
`main`. It builds both images, starts the stack, and runs 5 crash runs of
each experiment with the same settings as above. The job **fails if any run
violates any invariant** (`campaign --fail-on-violation`).

- Seeds come from the date (e.g. `2026122900`–`04` and `2026122950`–`54`),
  so each night tries kill schedules no earlier run has.
- The job summary has the results table and the seeds. The CSVs, per-run
  JSON and all four containers' logs are uploaded as an artifact (kept 30 days).
- You can also start it from the Actions tab ("Run workflow") and choose
  how many runs.

**Checked both ways.** On `main` the job is green: [run 52666417621](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52666417621),
all 10 runs held all seven invariants. To show it can fail, a throwaway
branch put v1's F3 bug back (the payment service ignored the idempotency
claim, so a repeated request was charged again). That job is red:
[run 52666431638](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52666431638),
with invariant 2 broken in 5/5 contention runs and 1/5 isolated runs. It
caught the isolated case even without deliberate duplicate sends, from
retries after kills alone. The run page's annotations name the broken
invariants and seeds, and you can see them without signing in. The branch
has been deleted, and its run stays in the Actions history.
