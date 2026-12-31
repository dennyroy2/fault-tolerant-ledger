# Fault-Tolerant Ledger

[![CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/ci.yml)
[![Nightly crash run](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/nightly-crash.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/nightly-crash.yml)
[![CodeQL](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/codeql.yml/badge.svg)](https://github.com/dennyroy2/fault-tolerant-ledger/actions/workflows/codeql.yml)

A payment ledger (Java 21, Spring Boot, PostgreSQL, Kafka) with a harness
that **tries to make it lose, duplicate or invent money**. The harness fires
concurrent payments and retries at the ledger while `SIGKILL`ing it at random
moments, then checks seven invariants against the database and Kafka.

Version 1 was written the way most people write it first, and the harness
broke it in every run. Version 2 fixes each failure, and the same harness
then finds nothing:

| | v1 | v2 |
|---|---:|---:|
| Crash runs | 20 | **200** |
| Services killed mid-flight | 184 | **859** |
| Payments committed | 92,861 | **1,018,859** |
| Runs that broke an invariant | 20 of 20 | **0 of 200** |
| Money created or destroyed | +$14,561.77 | **$0.00** |
| Requests charged twice or more | 1,584 | **0** |
| Kafka events lost | 134 | **0** |
| Duplicate notifications | 8 | **0** |

On top of that: OAuth2 between services, encryption at rest, a tamper-evident
audit log, a reconciliation job, sending limits, metrics, a load test that
finds the bottleneck (**~3,000 payments/s**, capped by one lock, shown by
removing it), a recorded AWS deployment and a React dashboard. A short
version of the crash campaign runs **every night in CI** and fails on any
violation.

![The dashboard under light load](docs/dashboard.gif)

## Architecture

```
                     ┌────────────── Keycloak (OAuth2) ──────────────┐
                     │ client-credentials tokens, one scope per call │
                     └───────────────────────▲───────────────────────┘
 clients ── POST /payments, Bearer JWT ──┐   │ signing keys
 (harness, dashboard)                    ▼   │
                     ┌───────────────────────┴─────────────────────────────┐
                     │ ledger-service (Spring Boot)                        │
                     │ ONE transaction per payment:                        │
                     │   claim the idempotency key → lock both accounts    │
                     │   (lower id first) → owner, limits, funds →         │
                     │   balances + 2 ledger lines → outbox row →          │
                     │   audit entry (HMAC chain)                          │
                     │ outbox relay ──(after commit, at-least-once)──┐     │
                     │ reconciliation job (every 15 min, read-only)  │     │
                     └───────────┬───────────────────────────────────┼─────┘
                                 ▼                                   ▼
                          PostgreSQL 17                        Kafka (KRaft)
                   accounts, payments, ledger lines,    topic payment-completed
                   idempotency keys, outbox, audit log           │
                                 ▲                               ▼
                                 └──── notification-service (dedupes by eventId)

 harness (Python): load + seeded SIGKILLs of both services, then checks the
 seven invariants directly against PostgreSQL and Kafka
```

Money is integer cents. Each payment is two ledger lines that sum to zero,
and the stored balance changes in the same transaction. Every design choice,
with the alternatives rejected, is in the [decisions log](docs/decisions.md)
(D1–D30).

## Run it

Needs Docker (Compose v2) and `openssl`. One command builds and starts
PostgreSQL, Kafka, Keycloak, both services and the dashboard, creating the
encryption and audit keys in `.env` the first time:

```bash
scripts/up.sh
```

Then open the dashboard at http://localhost:3000, or try the API (the
command prints these):

```bash
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=harness -d client_secret=harness-dev-secret \
  localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -s -X POST localhost:8080/accounts -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"openingBalance":10000}'          # → account 1
curl -s -X POST localhost:8080/accounts -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"openingBalance":0}'              # → account 2
curl -s -X POST localhost:8080/payments -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"requestId":"r1","fromAccountId":1,"toAccountId":2,"amount":2550}'
# Send it again: the same response, "Idempotent-Replayed: true", no money moved.
```

To watch it survive crashes (load, random kills, then the seven invariants;
needs Python 3.12+):

```bash
scripts/up.sh --crash-run
```

`scripts/up.sh --down` stops everything. More commands (running the services
from source, the harness, the tests) are in [Commands](#commands).

## The invariants

The harness checks these after every run ([`checker.py`](harness/harness/checker.py)),
and [`test_checker.py`](harness/tests/test_checker.py) proves the checker
catches each kind of corruption:

1. **Conservation.** Total balances equal total opening balances.
2. **Exactly-once payments.** Every acknowledged payment exists, and no request is applied twice.
3. **Balanced entries.** Every payment has exactly two ledger lines that sum to zero.
4. **Balances match history.** Every balance equals the sum of its ledger lines.
5. **No overdrafts.** No balance, stored or by history, is below zero.
6. **Events match payments.** Every committed payment has exactly one Kafka event, and no event exists for a payment that never committed.
7. **No duplicate side effects.** Every payment is notified exactly once.

## What broke in v1, and the fix

| # | Failure | Root cause | Fix |
|---|---|---|---|
| F1 | Lost updates created **+$14,561** | balance read, then written back as an absolute value; concurrent payments overwrote each other | row locks (`SELECT … FOR UPDATE`) — [D15](docs/decisions.md) |
| F2 | Overdrafts hidden by inflated balances | the same race | locks + `CHECK (balance >= 0)` |
| F3 | Requests charged up to 7× | `requestId` never checked; retries after a crash or timeout applied again | idempotency keys claimed in the payment transaction — [D16](docs/decisions.md) |
| F4 | Kafka events lost | event sent after commit; a kill in between lost it | transactional outbox — [D17](docs/decisions.md) |
| F5 | Duplicate notifications | consumer offset committed after the insert | consumer dedupes by `eventId` in its transaction — [D18](docs/decisions.md) |
| F6 | Deadlocks and retry storms | two accounts locked in opposite orders | lock the lower id first |

Each fix was measured on the same seeds and kill schedules before the next
one went in. Full evidence, with payment ids and timings:
[v1 failure catalogue](harness/results/V1-FAILURES.md) ·
[results, fix by fix](docs/results.md).

## What's proven, and where

Every claim links to the test that proves it, and the CI run where that test
passed on the current code. Runs: [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508)
(~200 tests on every push) ·
[nightly crash run](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909525)
(10 crash runs, fails on any violation) ·
[CodeQL](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909520).

| Claim | Proof | CI |
|---|---|---|
| No money is created, lost or double-charged across 200 crash runs with 859 kills. | [`v2-final-crash/runs.csv`](harness/results/v2-final-crash/runs.csv), [`v2-final-crash-isolated/runs.csv`](harness/results/v2-final-crash-isolated/runs.csv), checked by [`checker.py`](harness/harness/checker.py) | [nightly](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909525) |
| The nightly run really fails when a bug is back: v1's F3 reintroduced on a branch turned it red. | the red [run 52666431638](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52666431638), next to the green [52666417621](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52666417621) | — |
| 1,000 concurrent payments from one account leave correct balances; opposite-direction payments don't deadlock. | [`PaymentConcurrencyTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/payment/PaymentConcurrencyTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| The same request sent 100 times, in a row or at once, moves money once. | [`PaymentIdempotencyTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/payment/PaymentIdempotencyTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| An event left unpublished by a crash is sent again with the same `eventId`; rejected payments and replays add none. | [`OutboxTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/outbox/OutboxTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Duplicate deliveries of an event create exactly one notification. | [`NotificationServiceTests`](notification-service/src/test/java/com/dennyroy/notification_service/NotificationServiceTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Every call needs a valid token with the endpoint's scope (401/403); forged, expired and edited tokens are rejected. | [`ApiSecurityTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/security/ApiSecurityTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| A client can't read or send from another client's account. | [`AccountOwnershipTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountOwnershipTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Account numbers are stored encrypted (AES-256-GCM); a tampered or moved ciphertext fails loudly. | [`AccountNumberEncryptionTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/account/AccountNumberEncryptionTests.java), [`FieldEncryptorTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/crypto/FieldEncryptorTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Editing or deleting an audit entry in the database is detected at exactly that entry, even if the attacker recomputes the hash. | [`AuditLogTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/audit/AuditLogTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Malformed, oversized or out-of-range requests get a 400/413 problem response, never a 500 or a stack trace. | [`RequestValidationTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/web/RequestValidationTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Reconciliation finds each kind of hand-made corruption, and nothing on healthy data. | [`ReconciliationMismatchTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationMismatchTests.java), [`ReconciliationTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationTests.java); 0 after every nightly crash run | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508), [nightly](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909525) |
| Sending limits hold under concurrency: 200 requests at once against a limit of 10 make exactly 10 payments. | [`SendingLimitsTests`](ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| The ceiling is ~3,000 payments/s, set by the audit chain's lock: removing it raises the ceiling 32%. | [`step32-bench/bench.csv`](harness/results/step32-bench/bench.csv), [`step32-no-audit/bench.csv`](harness/results/step32-no-audit/bench.csv) | — (laptop) |
| It deploys to AWS, survives a reboot with its data, and exposes only 80/443. | [`deploy/EVIDENCE.md`](deploy/EVIDENCE.md); the template and production config are checked by the `deploy — config checks` job | [CI](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909508) |
| Dependencies are watched and the code is scanned. | [`dependabot.yml`](.github/dependabot.yml), [`codeql.yml`](.github/workflows/codeql.yml) | [CodeQL](https://github.com/dennyroy2/fault-tolerant-ledger/actions/runs/52901909520) |

The full tables, claim by claim: [security](docs/security.md) (26 claims) ·
[operations](docs/operations.md) (reconciliation, limits, metrics, load test).

## Performance

![Throughput and p99 latency against concurrency](docs/load-test.svg)

Closed-loop clients doubling from 1 to 256, on Docker Desktop with 10 cores
([details](docs/operations.md#load-test-and-the-bottleneck)):

| Scenario | Peak | p99 at the peak |
|---|---:|---:|
| Payments between 1,000 accounts | **2,988/s** (16 clients) | 17 ms |
| 90% of payments to one account | **2,313/s** (8 clients) | 22 ms |

**The bottleneck is the audit log's hash chain.** Each payment appends to it
under one global lock held until commit, so audit inserts and commit flushes
happen one at a time (~0.33 ms each). Evidence: `Lock:advisory` is the top
wait in `pg_stat_activity`; neither the ledger nor PostgreSQL uses more than
2.5 of 10 cores; a
bigger connection pool doesn't help (3,159/s with 40); and with the audit
append removed (a measurement-only patch) the ceiling rises 32% to 3,930/s
and the top wait moves to the write-ahead-log flush.

## Known limitations

- **One node.** One PostgreSQL, one Kafka broker (replication factor 1), one
  instance of each service. The harness proves no data is lost across
  crashes, not that the system stays up when a machine dies.
- **The audit chain serializes every payment** (~3,000/s ceiling above).
  That's the price of a single, checkable order of events.
- **200 crash runs, not thousands.** The roadmap asked for thousands; the
  campaign was about 1.8 hours on a laptop, plus 10 more runs every night.
- **Numbers are from a laptop** (Docker Desktop). Absolute throughput will
  differ on real hardware; the bottleneck analysis shouldn't.
- **Duplicate deliveries happen by design.** The outbox relay is
  at-least-once (11 of 200 runs resent events); correctness relies on the
  consumer deduplicating by `eventId`, which every run confirmed.
- **Reconciliation only reports.** It finds mismatches but never repairs
  them, and each run scans everything.
- **The AWS deployment isn't kept running** (about $55 a month): no backups,
  no high availability, Keycloak in dev mode. It was deployed, checked and
  torn down once ([evidence](deploy/EVIDENCE.md)).
- **The dashboard is local only.** It can see every account's payments, so it
  would need a login in front before going on a server.

## At 100× the traffic

At ~300,000 payments a second, here's what I'd change, in the order the
limits would hit:

1. **Take the audit chain off the payment path.** Write audit entries to the
   outbox and chain them in batches from a background job, or keep one chain
   per shard. That removes today's global lock.
2. **Shard the ledger by account.** Partition accounts across several
   PostgreSQL clusters (or Citus), with a payment between shards done as two
   local transactions linked by the outbox (debit, then credit) instead of
   one transaction.
3. **Spread out hot accounts.** Split a merchant-style account into
   sub-accounts that receive in parallel and are swept into the main one in
   batches.
4. **Replace the polling outbox relay with change data capture** (Debezium
   reading the write-ahead log), and run Kafka with 3+ brokers, replication
   factor 3 and many partitions keyed by account.
5. **Scale the stateless parts horizontally.** Several ledger instances behind
   a load balancer, rate limiting at the gateway, Keycloak clustered, and
   reads (the dashboard, reconciliation) from replicas.
6. **Make reconciliation incremental**, checking only what changed since the
   last run, and expire old idempotency keys so that table stays bounded.
7. **Run it across availability zones** with managed services (Aurora or RDS
   Multi-AZ, MSK), backups, and a load test on the real hardware before
   trusting any number above.

## Commands

```bash
# Infrastructure in Docker, services from source:
docker compose up -d                                              # PostgreSQL, Kafka, Keycloak
(set -a; . ./.env; cd ledger-service && ./mvnw spring-boot:run)   # :8080, needs both keys
(cd notification-service && ./mvnw spring-boot:run)               # :8081

# The harness:
cd harness && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/python -m harness crash --seed 7                        # one crash run
.venv/bin/python -m harness campaign --name my-run --runs 10 --seed 1 --fail-on-violation
.venv/bin/python -m harness metrics                               # live payments/s, p99, backlog
.venv/bin/python -m harness bench --name my-bench                 # the load test (~13 min)

# Tests (CI runs all of them on every push):
(cd ledger-service && ./mvnw verify)          # Testcontainers: real PostgreSQL + Kafka
(cd notification-service && ./mvnw verify)
(cd harness && .venv/bin/python -m pytest)    # needs the compose PostgreSQL
(cd dashboard && npm ci && npm run build && npm test)
```

## More

- [Decisions log](docs/decisions.md): D1–D30, each with what was rejected and why
- [Crash harness results](docs/results.md): how it works, every experiment, the nightly run
- [Security](docs/security.md) · [Operations](docs/operations.md) · [Dashboard](dashboard/README.md) · [AWS deployment](deploy/README.md)
- [Keycloak clients and scopes](keycloak/README.md) · [Roadmap](LEDGER-ROADMAP.md)

**Tech:** Java 21 · Spring Boot 4 · Spring Security (OAuth2 resource server) ·
Keycloak 26 · Spring JDBC (no ORM) · PostgreSQL 17 · Flyway · Kafka 4.1 (KRaft) ·
JUnit 5 · Testcontainers · Python 3.12 (httpx, psycopg, confluent-kafka, pytest) ·
React 19 + TypeScript (Vite, Vitest) · Node · Docker Compose · GitHub Actions ·
AWS (CloudFormation, EC2, Secrets Manager) · Caddy
