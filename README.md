# Fault-Tolerant Ledger

[![CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/ci.yml)
[![Nightly crash run](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/nightly-crash.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/nightly-crash.yml)
[![CodeQL](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/codeql.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/codeql.yml)

A payment ledger in Java/Spring Boot that moves money between accounts,
announces every payment over Kafka, and **tests whether it can lose,
duplicate, or invent money** with an automated harness that fires
concurrent payments at it while killing it at random moments.

Version 1 is built the way most people would write it first: it works one
request at a time and is wrong under concurrency and crashes. The harness
catches each failure. Version 2 fixes them one at a time, and the same
harness then finds nothing.

**Status:** v1 + crash harness done (Phases 0–2). v2 fixes done and measured (Steps 18–22): **200 crash runs, 859 kills, 1,018,859 payments, zero invariant violations.** Step 23 done: a shorter version of that campaign runs [every night in CI](#nightly-crash-run-in-ci) and fails on any violation. Phase 4 (security) done (Steps 24–28): [OAuth2 between services, account ownership, encryption at rest, a tamper-evident audit log, strict input validation, and dependency and code scanning](#security), each claim linked to its test. Phase 5 (operations) in progress: Step 29 done, a [reconciliation job](#reconciliation); Step 30 done, [daily and per-minute sending limits](#sending-limits); Step 31 done, [metrics](#metrics); Step 32 done, a [load test that finds the bottleneck](#load-test-and-the-bottleneck). Phase 6 (ship it) started: Step 33 done: [deployment to AWS](deploy/README.md), [deployed once, rebooted and torn down](deploy/EVIDENCE.md), with every check passing. Step 34 done: a read-only [dashboard](#dashboard).
[Full roadmap](LEDGER-ROADMAP.md) · [Decisions log](docs/decisions.md) ·
[v1 failure catalogue](harness/results/V1-FAILURES.md)

---

## Architecture

```
            1. client-credentials token
  clients ◄──────────────────────────────────── Keycloak 26 (:8180), realm "ledger"
  (harness load
   generator)  2. POST /accounts, POST /payments
               Authorization: Bearer <JWT>
          ───────────────────────────────────►  ledger-service (Spring Boot, :8080)
                                                  │  checks the JWT and its scope, then
                                                  │  one DB transaction per payment:
                                                  │  balances + payment + 2 ledger lines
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

## Security

Each claim links to the test that proves it. The tests run in CI on every push.

| Claim | Proof |
|---|---|
| Every API call needs a JWT access token from Keycloak (OAuth2 client credentials). No token gets **401**. | [`ApiSecurityTests.requestsWithoutATokenGet401`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| Malformed, expired, wrongly signed, wrong-issuer and wrong-audience tokens get **401**. | [`untrustworthyTokensGet401`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| Editing a token's payload, e.g. to add a scope, gets **401**. | [`aTokenWhosePayloadWasEditedGets401`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| Each endpoint needs its own scope (`payments:write`, `accounts:write`, `accounts:read`). A token without it gets **403**, and the rejected request moves no money. | [`tokensWithoutTheEndpointsScopeGet403`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java), [`eachScopeIsEnoughForItsOwnEndpoint`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| Endpoints not on the list are denied, even with every scope. | [`endpointsThatAreNotListedAreDeniedEvenWithAllScopes`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| The caller's identity, which scopes idempotency keys, comes from the signed token, not from a header the caller controls. | [`theClientComesFromTheTokenNotFromAHeader`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) |
| An account belongs to the client whose token opened it. It can't be opened in another client's name. | [`AccountOwnershipTests.theOwnerIsTheClientThatOpenedTheAccountNotTheBody`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountOwnershipTests.java) |
| Client B gets **403** reading client A's account, and sees no balance or history. | [`clientBCannotReadClientAsAccount`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountOwnershipTests.java) |
| Client B gets **403** sending money from client A's account, and nothing moves. Paying *into* another client's account is allowed. | [`clientBCannotSendMoneyFromClientAsAccount`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountOwnershipTests.java), [`anyoneCanPayIntoAnotherClientsAccount`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountOwnershipTests.java) |
| Account numbers are encrypted (AES-256-GCM) before they're stored. The raw database row holds only ciphertext; the owner gets the plaintext back through the API. | [`AccountNumberEncryptionTests.theDatabaseHoldsCiphertextAndTheApiReturnsThePlaintext`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountNumberEncryptionTests.java) |
| The same number on two accounts is stored as different bytes (random nonce), so equal numbers can't be spotted in the database. | [`theSameNumberOnTwoAccountsIsStoredDifferently`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountNumberEncryptionTests.java), [`FieldEncryptorTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/crypto/FieldEncryptorTests.java) |
| A ciphertext altered in place, copied onto another account, or read with a different key fails loudly (**500**, nothing revealed) instead of returning wrong data. | [`ciphertextCopiedToAnotherAccountDoesNotDecryptThere`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountNumberEncryptionTests.java), [`changingAnyStoredByteMakesDecryptionFail`](ledger-service/src/test/java/com/dennyroy/ledger_service/crypto/FieldEncryptorTests.java), [`anotherKeyCannotDecrypt`](ledger-service/src/test/java/com/dennyroy/ledger_service/crypto/FieldEncryptorTests.java) |
| The key comes only from the `LEDGER_ENCRYPTION_KEY` environment variable. Without a valid key the service refuses to start. | [`refusesToStartWithoutAValidKey`](ledger-service/src/test/java/com/dennyroy/ledger_service/crypto/FieldEncryptorTests.java) |
| No encryption key is committed: tests generate a random one per run, `.env` is gitignored, and CI fails if a key-like value is tracked. | [`check-no-committed-key.sh`](scripts/check-no-committed-key.sh), the `no encryption key in the repo` job in [`ci.yml`](.github/workflows/ci.yml) |
| Every account opened and every payment made appends an audit entry **in the same transaction**, so a crash can't leave a change without its entry. Replays and refused requests append nothing. | [`AuditLogTests.openingAnAccountAndPayingEachAppendOneEntry`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java), [`replaysAndRefusalsAppendNothing`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java); after every nightly crash run the harness checks entries = accounts + payments |
| The audit log is append-only: the application's database connection can't `UPDATE`, `DELETE` or `TRUNCATE` it. | [`theApplicationsConnectionCannotChangeOrRemoveEntries`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java) |
| Editing one old entry directly in the database is reported by the verifier **at exactly that entry**. | [`editingOneOldEntryIsReportedAtExactlyThatEntry`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java) |
| Recomputing the hash after an edit doesn't hide it: entries are chained with HMAC-SHA256 under a key the database never sees. Deleting an entry is reported at the gap. | [`recomputingThePlainHashDoesNotHideAnEdit`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java), [`deletingAnEntryIsReportedAtTheEntryAfterTheGap`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java), [`AuditHasherTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditHasherTests.java) |
| Concurrent payments still form one unbroken chain. | [`concurrentPaymentsStillFormOneUnbrokenChain`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java) |
| Malformed bodies (not JSON, a duplicated field, trailing content, no body, the wrong JSON type) get **400**. A fractional amount like `10.7` is rejected, not truncated to 10 cents, and a number sent as a string isn't converted. | [`RequestValidationTests.bodiesThatAreNotValidJsonGet400`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`aFractionalAmountIsRejectedNotTruncated`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`aDuplicatedFieldIsRejected`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`numbersSentAsStringsAndViceVersaAreRejected`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java) |
| Negative, zero and out-of-range values (amount, account ids, opening balance) get **400** naming each field. Nothing moves. | [`negativeAndZeroValuesGet400NamingTheField`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`valuesOverTheLimitsGet400`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java) |
| Missing fields get **400** listing every one. Request ids with spaces, control characters or NUL bytes get 400, not a 500. | [`everyMissingFieldIsListed`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`badRequestIdsGet400NotA500`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java) |
| Bodies over 16 KiB get **413**, with or without a Content-Length. | [`aBodyOverTheLimitGets413`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`aChunkedBodyOverTheLimitGets413Too`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java) |
| Every error, including 401, 403, 413 and 415, is an RFC 7807 problem response with no stack trace, exception name or rejected value. Unexpected errors are a generic 500. | the `assertProblem` check in every test above, [`unauthorizedAndForbiddenAreProblemResponsesWithTheBearerHeaderKept`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java), [`ApiExceptionHandlerTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/ApiExceptionHandlerTests.java) |
| Dependencies are watched (Dependabot: Maven, pip, Actions, Docker images) and the code is scanned (CodeQL: Java, Python, workflows) in CI. | [`dependabot.yml`](.github/dependabot.yml), [`codeql.yml`](.github/workflows/codeql.yml) and its badge above |
| The real Keycloak wiring (issuer, audience, JWKS, scopes) works end to end. | the [nightly crash run](#nightly-crash-run-in-ci): every harness request goes through it |

Clients and scopes are in [`keycloak/`](keycloak/README.md), and the design
is in [D20](docs/decisions.md), [D21](docs/decisions.md) and [D22](docs/decisions.md) (encryption), [D23](docs/decisions.md) (audit log) and [D24](docs/decisions.md) (validation and errors). The client secrets in the realm file are for
local development only.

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

Raw data: [`v2-final-crash/runs.csv`](harness/results/v2-final-crash/runs.csv),
[`v2-final-crash-isolated/runs.csv`](harness/results/v2-final-crash-isolated/runs.csv),
plus one JSON per run with the kill schedule and every checker result.

### Nightly crash run in CI

[`nightly-crash.yml`](.github/workflows/nightly-crash.yml) runs a short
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

---

## Reconciliation

Every 15 minutes (and on demand), the ledger checks itself and records the
result (Step 29, [D25](docs/decisions.md)). It reads one consistent snapshot
and checks that:

- money is conserved (total balances = total opening balances);
- every stored balance equals the sum of its ledger lines, and none is negative;
- every payment has exactly its two ledger lines (-amount, +amount);
- every payment has exactly one outbox event, the event says what the payment
  says, and none stays unpublished for more than 5 minutes;
- the audit chain is intact and every account and payment has its entry.

It only reports; it never changes data. Each run and each mismatch is stored
(`reconciliation_runs`, `reconciliation_mismatches`), and mismatches are logged
at ERROR. After every crash run the harness runs it too, so the ledger's own
Java check and the harness's Python checker have to agree.

| Claim | Proof |
|---|---|
| Healthy data: zero mismatches, even while payments commit during the run. | [`ReconciliationTests.healthyDataHasZeroMismatches`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationTests.java), [`paymentsCommittingDuringTheRunAreNotFalseMismatches`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationTests.java), and 0 after every nightly crash run |
| A mismatch created by hand is flagged, and nothing else is: a balance edited outside the ledger, a missing ledger line, a missing, duplicated, altered or stuck event, a deleted audit entry. | [`ReconciliationMismatchTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationMismatchTests.java) (one test per kind) |
| It catches the deletion of the newest audit entry, which the hash chain alone can't (D23). | [`deletingTheNewestAuditEntryIsCaughtHereThoughTheChainCannotSeeIt`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationMismatchTests.java) |

```bash
# Run it now (the "auditor" client; see Running it below for getting a token):
curl -s -X POST localhost:8080/reconciliation/runs -H "Authorization: Bearer $AUDIT"
curl -s localhost:8080/reconciliation/runs/latest  -H "Authorization: Bearer $AUDIT"
```

## Sending limits

Money leaving an account is limited two ways (Step 30, [D26](docs/decisions.md)):

- **daily:** at most $10,000.00 sent in any rolling 24 hours (`ledger.limits.daily-send-cents`);
- **velocity:** at most 30 payments sent in any rolling 60 seconds (`ledger.limits.payments-per-minute`).

An account can be opened with stricter limits of its own
(`"dailySendLimit"`, `"paymentsPerMinute"`), never looser ones. Receiving is
never limited. Over the daily limit a payment gets **422
`daily-limit-exceeded`**; over the velocity limit, **429
`velocity-limit-exceeded`** with a `Retry-After` header. A refused payment
stores nothing, so the same request can be retried once the window has moved.

The check runs under the sender's row lock (the one from Step 18), so payments
from one account are counted one at a time and concurrent requests can't
slip past a limit together.

| Claim | Proof |
|---|---|
| The payment after the Nth in a minute is refused with 429 and Retry-After; the window rolls forward. | [`velocityLimitRefusesThePaymentAfterTheNth`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`velocityWindowRollsForward`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| A payment that would take the last 24 hours over the daily limit is refused with 422; exactly the limit is allowed. | [`dailyLimitRefusesAPaymentThatWouldExceedIt`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`aSinglePaymentAboveTheDailyLimitIsRefused`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`dailyWindowIsRolling24Hours`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| The limits hold under concurrent requests: 200 at once against a limit of 10 gives exactly 10 payments, for each limit and for both together with the balance. | [`velocityLimitHoldsUnderConcurrentRequests`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`dailyLimitHoldsUnderConcurrentRequests`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`bothLimitsAndTheBalanceHoldTogetherUnderConcurrency`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| Limits are per account, only limit sending, and a refusal stores nothing. | [`limitsArePerAccountAndOnlyLimitSending`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`aRefusalStoresNothingAndTheSameRequestMaySucceedLater`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| An account can't raise its own limits above the service's. | [`anAccountCannotRaiseItsLimitsAboveTheService`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |

The Docker Compose stack raises both limits, because the crash harness sends
hundreds of payments a minute from each account. Run it with
`LEDGER_LIMITS_PAYMENTS_PER_MINUTE=30 LEDGER_LIMITS_DAILY_SEND_CENTS=1000000`
to get the real ones.

## Metrics

The ledger publishes its metrics at `/actuator/prometheus` (Prometheus text
format) and `/actuator/metrics` (JSON), for any client with the
`metrics:read` scope, such as the `monitoring` client (Step 31,
[D27](docs/decisions.md)). `/actuator/health` stays public.

| Metric | What it is |
|---|---|
| `ledger_payments_total{outcome, reason}` | payment requests: `completed`, `replayed`, `rejected` (reason: `insufficient_funds`, `daily_limit`, `velocity_limit`, `not_account_owner`, `account_not_found`, `idempotency_key_reused`, `invalid_payment`), `failed` |
| `ledger_payment_latency_seconds{quantile}` | p50, p95 and p99 of the payment logic over about the last 30 s, computed in the service |
| `http_server_requests_seconds_bucket{uri="/payments"}` | Spring's request timer with histogram buckets, for `histogram_quantile` in Prometheus |
| `ledger_outbox_backlog_events` | events committed but not yet acknowledged by Kafka |
| `ledger_outbox_oldest_age_seconds` | how long the oldest of those has waited |
| `ledger_outbox_published_events_total`, `ledger_outbox_relay_failures_total` | what the relay published, and batches it had to retry |
| `ledger_reconciliation_mismatches` | mismatches in the latest reconciliation run |

`python -m harness metrics` prints them live, one line every 2 seconds.
Here it ran next to a 30-second load run, with Kafka paused for 10 seconds
in the middle. The backlog climbs while payments keep being accepted, then
drains within one scrape of Kafka coming back:

```
t=  14.1s  paid/s=  653.0  p50=   1.4ms  p99=   6.5ms  backlog=   45  oldest=  0.1s  rejected: insufficient_funds=20
t=  16.1s  paid/s=  581.7  p50=   1.4ms  p99=   5.8ms  backlog=  737  oldest=  1.1s  rejected: insufficient_funds=6
t=  18.2s  paid/s=  712.7  p50=   1.4ms  p99=   5.2ms  backlog= 2170  oldest=  3.1s  rejected: insufficient_funds=7
t=  20.2s  paid/s=  575.5  p50=   1.5ms  p99=  10.5ms  backlog= 3326  oldest=  5.1s  rejected: insufficient_funds=12
t=  22.2s  paid/s=  217.8  p50=   1.6ms  p99=  10.0ms  backlog= 3764  oldest=  7.1s  rejected: insufficient_funds=11
t=  24.2s  paid/s=  235.0  p50=   1.6ms  p99=   8.9ms  backlog= 4236  oldest=  9.1s  rejected: insufficient_funds=8
t=  26.2s  paid/s=  381.2  p50=   1.6ms  p99=  15.2ms  backlog=    9  oldest=  0.1s  rejected: insufficient_funds=17
```

| Claim | Proof |
|---|---|
| Every outcome is counted with its reason, and every request is timed. | [`everyOutcomeIsCountedWithItsReason`](ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |
| p50/p95/p99 can be read straight from the endpoint, with no Prometheus server. | [`latencyPercentilesAreReadableFromThePrometheusEndpoint`](ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |
| The backlog gauge counts unpublished events and the age of the oldest. | [`backlogCountsUnpublishedEvents`](ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/OutboxMetricsTests.java) |
| Metrics need `metrics:read`, and that scope allows nothing else. | [`metricsNeedTheMetricsScopeAndHealthStaysPublic`](ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |

```bash
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=monitoring \
  -d client_secret=monitoring-dev-secret \
  localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -s localhost:8080/actuator/prometheus -H "Authorization: Bearer $TOKEN" | grep '^ledger_'
cd harness && .venv/bin/python -m harness metrics --duration 60
```

## Load test and the bottleneck

Throughput and p99 latency as concurrency doubles from 1 to 256 closed-loop
clients (Step 32, [D28](docs/decisions.md)). Each level is a 3 s warm-up and
12 s of measurement, after 10 s of unmeasured load that warms up the JVM.
Two scenarios: **spread**, payments between random pairs of 1,000 accounts;
and **hot account**, where 90% of payments go to one account.

![Throughput and p99 latency against concurrency](docs/load-test.svg)

**The ceiling is about 3,000 payments/s** (2,988/s at 16 clients) for spread
and **about 2,300/s** (2,313/s at 8 clients) for the hot account, on Docker
Desktop with 10 cores. More clients past that point add no throughput (it
drifts down to about 2,340/s and 1,640/s) and only add queueing: p99 goes
from 17 ms at 16 clients to 272 ms at 256.

**What limits it: the audit chain's global lock.** Every payment's last step
appends to the hash chain (D23) under one `pg_advisory_xact_lock`, held until
commit. The audit insert and the commit's write-ahead-log flush therefore
happen one payment at a time, about 0.33 ms each, which is about 3,000 a
second.
- **Lock waits:** from 16 clients on, `Lock:advisory` is the top wait in
  `pg_stat_activity`: 5–6 of the ~10 busy connections at every level.
- **Not CPU:** with the audit chain on, neither service uses more than 2.5
  of the 10 cores in any run (ledger ≤ 252%, PostgreSQL ≤ 216%).
- **Not the load generator:** it never uses more than 3.6 cores for its 8
  processes.
- **Not the connection pool:** with 40 connections instead of 10 the best is
  3,159/s, no higher. The extra connections queue on the same lock (32 of
  40 waiting on it), and at 16 clients a bigger pool is actually slower
  (1,716/s), because more sessions fight over the one lock.
- **The cause, by removing it:** with the audit append taken out (a
  measurement-only [patch](harness/results/step32-bench/experiment-no-audit.patch),
  never committed), the advisory waits disappear and the ceiling rises 32%
  to 3,930/s. The top wait then becomes `LWLock:WALWrite`: the write-ahead-log
  flush itself, the next limit.

**The hot account has a lower ceiling** for a different lock. Every payment
locks its receiver's row (D15) and holds the lock until commit, including
the wait for the audit lock. So hot-account payments queue on that one row:
`Lock:tuple` and `Lock:transactionid` account for about 8 of the 10 busy
connections, and CPU falls to about one core each.

Raw data, one row per level with all the evidence columns:
[`step32-bench/bench.csv`](harness/results/step32-bench/bench.csv),
[`step32-pool40/bench.csv`](harness/results/step32-pool40/bench.csv),
[`step32-no-audit/bench.csv`](harness/results/step32-no-audit/bench.csv).
Rerun it with:

```bash
cd harness
.venv/bin/python -m harness bench --name my-bench               # both scenarios, 1..256 clients (~13 min)
LEDGER_DB_POOL_SIZE=40 .venv/bin/python -m harness bench --name my-pool40 --scenario spread --levels 16,32,64,128
.venv/bin/python -m harness chart results/my-bench/bench.csv --out my-bench.svg
```

## Dashboard

![The dashboard under light load](docs/dashboard.gif)

A read-only operator page ([`dashboard/`](dashboard/), Step 34,
[D30](docs/decisions.md)), React + TypeScript, refreshing every 2 seconds:
- **Recent payments** across every account, from a new endpoint,
  `GET /payments/recent` (`audit:read`;
  [RecentPaymentsTests](ledger-service/src/test/java/com/dennyroy/ledger_service/payment/RecentPaymentsTests.java)).
- **Rejections by reason, p99 latency and the outbox backlog**, from the
  ledger's [metrics](#metrics).
- **The latest reconciliation run**, with a "books balance" badge.
- **The crash harness results** committed in `harness/results`: v1's
  violations next to v2's zero, and the load test's peak.

The browser never gets a token. A small Node server
([`server.mjs`](dashboard/server/server.mjs), no dependencies) holds the
`dashboard` client's secret, fetches tokens itself, and forwards a fixed list
of `GET`s to the ledger; any other path is 404 and any other method 405
([tests](dashboard/server/lib.test.mjs)). It also sets a strict Content
Security Policy.

```bash
docker compose --profile apps --profile dashboard up -d   # then open http://localhost:3000
```

It has its own Compose profile and listens on 127.0.0.1 only, so neither the
crash harness nor the AWS deployment runs it. [Still image](docs/dashboard.png).

## Deploying to AWS

[`deploy/`](deploy/README.md) runs the same Compose stack on one EC2
instance (Step 33, [D29](docs/decisions.md)):
- **HTTPS:** Caddy sits in front and gets its certificate from Let's Encrypt.
- **Ports:** only 80 and 443 are open.
- **Secrets:** from AWS Secrets Manager.
- **Reboots:** a systemd unit restarts the stack at every boot.

It costs about $55.50 a month on demand, so it isn't left running: it was
[deployed once, checked and torn down](deploy/EVIDENCE.md). First boot took
6 minutes, the API was back 55 seconds after a reboot with every balance
intact, and only ports 80 and 443 answered. The runbook has every command, a
smoke test (`deploy/smoke-test.sh`) and the known limitations. CI checks the
template and the production config on every push.

## Running it

Requirements: Docker, Java 21, Python 3.12.

```bash
# Once: an encryption key for account numbers (Step 26) and an HMAC key for
# the audit chain (Step 27). .env is gitignored; Docker Compose reads it.
# Keep it: new keys can't read old numbers or verify the old chain.
echo "LEDGER_ENCRYPTION_KEY=$(openssl rand -base64 32)" > .env
echo "LEDGER_AUDIT_KEY=$(openssl rand -base64 32)" >> .env

# Infrastructure only (PostgreSQL + Kafka + Keycloak), then run the services from source:
docker compose up -d
(set -a; . ./.env; cd ledger-service && ./mvnw spring-boot:run)   # :8080, needs both keys
(cd notification-service && ./mvnw spring-boot:run)    # :8081

# Or everything in containers (what the harness uses):
docker compose --profile apps up -d --build
```

```bash
# Try it. First get an access token (dev-only secret, see keycloak/README.md);
# the "harness" client may open accounts and make payments.
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=harness \
     -d client_secret=harness-dev-secret \
     localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -s -X POST localhost:8080/accounts -H "Authorization: Bearer $TOKEN" \
     -H 'Content-Type: application/json' -d '{"openingBalance":10000}'   # owned by "harness"
curl -s -X POST localhost:8080/accounts -H "Authorization: Bearer $TOKEN" \
     -H 'Content-Type: application/json' \
     -d '{"openingBalance":0,"accountNumber":"GB29NWBK60161331926819"}'   # stored encrypted
curl -s -X POST localhost:8080/payments -H "Authorization: Bearer $TOKEN" \
     -H 'Content-Type: application/json' \
     -d '{"requestId":"r1","fromAccountId":1,"toAccountId":2,"amount":2550}'
# Verify the audit chain (the "auditor" client may do only this):
AUDIT=$(curl -s -d grant_type=client_credentials -d client_id=auditor \
     -d client_secret=auditor-dev-secret \
     localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -s localhost:8080/audit/verification -H "Authorization: Bearer $AUDIT"
# {"intact":true,"entriesChecked":3,"headSeq":3,"headHash":"…","breaks":[]}
# Send the same payment again: same response, header "Idempotent-Replayed: true",
# no money moved. Without the Authorization header: 401. Tokens last 5 minutes.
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
.venv/bin/python -m harness campaign --name my-run --runs 10 --seed 1 --fail-on-violation   # exit 1 on any violation (CI)
.venv/bin/python -m harness summarize results/my-run/runs.csv
```

### Tests

```bash
(cd ledger-service && ./mvnw verify)          # Testcontainers: real PostgreSQL + Kafka; random key per run
(cd notification-service && ./mvnw verify)
(cd harness && .venv/bin/python -m pytest)    # needs the compose PostgreSQL running
```

CI runs all three on every push ([`ci.yml`](.github/workflows/ci.yml)).

## Tech

Java 21 · Spring Boot 4 · Spring Security (OAuth2 resource server) · Keycloak 26 · Spring JDBC (no ORM) · PostgreSQL 17 · Flyway ·
Kafka 4.1 (KRaft) · JUnit 5 · Testcontainers · Python 3.12 (httpx,
psycopg, confluent-kafka, pytest) · React 19 + TypeScript (Vite, Vitest) · Node · Docker Compose · GitHub Actions
