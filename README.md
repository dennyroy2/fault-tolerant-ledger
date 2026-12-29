# Fault-Tolerant Ledger

A payment ledger in Java/Spring Boot that moves money between accounts,
announces every payment over Kafka, and **tests whether it can lose,
duplicate, or invent money** with an automated harness that fires
concurrent payments at it while killing it at random moments.

Version 1 is built the way most people would write it first: it works one
request at a time and is wrong under concurrency and crashes. The harness
catches each failure. Version 2 (in progress) fixes them one at a time.

**Status:** v1 + crash harness done (Phases 0–2). Phase 3 fixes in progress: Steps 18–21 (row locks, idempotency keys, outbox, idempotent consumer) measured. Step 22 (full v2 run) next.
[Full roadmap](LEDGER-ROADMAP.md) · [Decisions log](docs/decisions.md) ·
[v1 failure catalogue](harness/results/V1-FAILURES.md)

---

## Architecture

```
               POST /accounts, POST /payments
  clients ───────────────────────────────────►  ledger-service (Spring Boot, :8080)
  (harness load                                   │  one DB transaction per payment:
   generator)                                     │  balances + payment + 2 ledger lines
                                                  │
                                    ┌─────────────┴───────────┐
                                    ▼                         ▼  after commit
                             PostgreSQL 17              Kafka 4.1 (KRaft)
                           schema "public":            topic "payment-completed"
                           accounts, payments,                │
                           ledger_entries                     ▼
                           schema "notification": ◄── notification-service (:8081)
                           notifications               one row per event consumed

  harness (Python) ── SIGKILLs both services on a seeded schedule, then reads
                      PostgreSQL + Kafka directly and checks the invariants
```

- Money is stored as integer cents (`BIGINT`), never floating point.
- Each payment writes two ledger lines (−amount on the sender, +amount on the
  receiver), and the account's stored balance is updated in the same transaction.
- The two services share only the Kafka event's JSON format, and each owns
  its own schema.

## The invariants

The harness checks these after every run ([`checker.py`](harness/harness/checker.py)):

1. **Conservation.** The total of all balances equals the total of all opening balances.
2. **Exactly-once payments.** Every acknowledged payment exists, and no request is applied twice.
3. **Balanced entries.** Every payment has exactly two ledger lines, and they sum to zero.
4. **Balances match history.** Every account's balance equals the sum of its ledger lines.
5. **No overdrafts.** No balance (stored or by history) is below zero.
6. **Events match payments.** Every committed payment has exactly one Kafka event (one `eventId`), and no event exists for a payment that never committed. Delivery is at-least-once, so the same event can arrive twice. Those copies are counted as *duplicate deliveries* and deduplicated by the consumer (invariant 7), but aren't a violation ([D19](docs/decisions.md)).
7. **No duplicate side effects.** Every payment is notified exactly once.

## How the harness works

Each run ([`harness/`](harness/), Python):

1. **Reset.** Stop the services, empty every table, delete and recreate the
   Kafka topic and the consumer group's offsets, then start the services again.
2. **Load** ([`loadgen.py`](harness/harness/loadgen.py)). N concurrent
   clients send payments between a pool of accounts. Some send the same
   request ID twice at once. On a timeout or error they **retry with the same
   request ID**, like real clients that can't know whether the first attempt
   worked. Every 201 is logged as an acknowledgement.
3. **Faults** ([`faults.py`](harness/harness/faults.py)). At the same time,
   both services are `SIGKILL`ed and restarted on a schedule computed from the
   **seed**, so any failing run can be replayed with the same kills.
4. **Recover and check.** Restart everything, wait until the notification
   consumer has caught up, read every Kafka event, and check the seven
   invariants against PostgreSQL. Each violation is reported with the
   invariant, the records and the amount.
5. **Record.** One CSV row per run, plus a JSON file with every violation
   ([`harness/results/`](harness/results/)).

The checker itself is tested: [`test_checker.py`](harness/tests/test_checker.py)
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
is in the **[v1 failure catalogue](harness/results/V1-FAILURES.md)**.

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

**Step 18** ([D15](docs/decisions.md)): both accounts are locked with
`SELECT ... FOR UPDATE`, lower id first, before the funds check, and V3 adds
`CHECK (balance >= 0)`. Invariants 1, 4 and 5 now hold in all 15 runs.
Deadlocks are gone, so the no-crash runs needed zero retries and throughput
went up about 3.2×. The failures that remain are the ones Steps 19–21 target.
There are *more* of them in absolute numbers only because about 4× as many
payments went through, so more duplicates were sent and more payments were in
flight at each kill.

**Step 19** ([D16](docs/decisions.md)): `(client, requestId)` is claimed
in the payment transaction, and repeats get the stored response. **No request
was charged twice in 25 runs**, including the thousands of retries after
crashes and timeouts. The no-crash experiment is now **clean on all seven
invariants**. What's left is crash-only: lost events (F4) and duplicate
notifications (F5). Duplicate notifications are frequent because Spring Kafka
commits offsets per poll *batch*, so a kill mid-batch redelivers everything
that batch had already handled.

**Step 20** ([D17](docs/decisions.md)): the event is written to an outbox
table in the payment transaction, and a relay publishes it after commit.
**No event was lost in 25 runs** (v1: 134), and there were still no phantom
events. As designed, the relay is at-least-once: in 2 runs a kill landed after
Kafka's ack but before the batch was marked sent, so 51 events were sent twice.
Every copy had the same `eventId`. Those copies are what Step 21's consumer
deduplicates.

**Step 21** ([D18](docs/decisions.md)): the consumer records each `eventId`
in the same transaction as the notification and skips repeats. **0 duplicate
notifications in 25 runs** (Step 20: 521). It skipped 1,164 redeliveries in
the last campaign alone. **All seven invariants held in all 25 runs** under
the current definition ([D19](docs/decisions.md)). Two isolated runs had
75 resent Kafka copies, all deduplicated (0 duplicate notifications). Those
two runs were measured with the older, copy-counting checker, so the CSV
marks them as invariant 6 violations.

---

## Running it

Requirements: Docker, Java 21, Python 3.12.

```bash
# Infrastructure only (PostgreSQL + Kafka), then run the services from source:
docker compose up -d
(cd ledger-service && ./mvnw spring-boot:run)          # :8080
(cd notification-service && ./mvnw spring-boot:run)    # :8081

# Or everything in containers (what the harness uses):
docker compose --profile apps up -d --build
```

```bash
# Try it
curl -s -X POST localhost:8080/accounts -H 'Content-Type: application/json' \
     -d '{"ownerClient":"alice","openingBalance":10000}'
curl -s -X POST localhost:8080/payments -H 'Content-Type: application/json' \
     -H 'X-Client-Id: alice-app' \
     -d '{"requestId":"r1","fromAccountId":1,"toAccountId":2,"amount":2550}'
# Send the same request again: same response, header "Idempotent-Replayed: true",
# no money moved.
```

### The harness

```bash
cd harness
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
docker compose -f ../docker-compose.yml --profile apps up -d --build

.venv/bin/python -m harness check                      # check invariants on current data
.venv/bin/python -m harness schedule --seed 7          # show a seed's kill schedule
.venv/bin/python -m harness crash --seed 7             # one full crash run
.venv/bin/python -m harness campaign --name my-run --runs 10 --seed 1
.venv/bin/python -m harness summarize results/my-run/runs.csv
```

### Tests

```bash
(cd ledger-service && ./mvnw verify)          # Testcontainers: real PostgreSQL + Kafka
(cd notification-service && ./mvnw verify)
(cd harness && .venv/bin/python -m pytest)    # needs the compose PostgreSQL running
```

CI runs all three on every push ([`ci.yml`](.github/workflows/ci.yml)).

## Tech

Java 21 · Spring Boot 4 · Spring JDBC (no ORM) · PostgreSQL 17 · Flyway ·
Kafka 4.1 (KRaft) · JUnit 5 · Testcontainers · Python 3.12 (httpx,
psycopg, confluent-kafka, pytest) · Docker Compose · GitHub Actions
