# Operations

Phase 5 (Steps 29–32): the ledger checks itself, limits money leaving an account, publishes metrics, and was load-tested to find its bottleneck.

## Reconciliation

Every 15 minutes (and on demand), the ledger checks itself and records the
result (Step 29, [D25](decisions.md)). It reads one consistent snapshot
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
| Healthy data: zero mismatches, even while payments commit during the run. | [`ReconciliationTests.healthyDataHasZeroMismatches`](../ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationTests.java), [`paymentsCommittingDuringTheRunAreNotFalseMismatches`](../ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationTests.java), and 0 after every nightly crash run |
| A mismatch created by hand is flagged, and nothing else is: a balance edited outside the ledger, a missing ledger line, a missing, duplicated, altered or stuck event, a deleted audit entry. | [`ReconciliationMismatchTests`](../ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationMismatchTests.java) (one test per kind) |
| It catches the deletion of the newest audit entry, which the hash chain alone can't (D23). | [`deletingTheNewestAuditEntryIsCaughtHereThoughTheChainCannotSeeIt`](../ledger-service/src/test/java/com/dennyroy/ledger_service/reconciliation/ReconciliationMismatchTests.java) |

```bash
# Run it now (the "auditor" client; getting a token: README, "Run it"):
curl -s -X POST localhost:8080/reconciliation/runs -H "Authorization: Bearer $AUDIT"
curl -s localhost:8080/reconciliation/runs/latest  -H "Authorization: Bearer $AUDIT"
```

## Sending limits

Money leaving an account is limited two ways (Step 30, [D26](decisions.md)):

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
| The payment after the Nth in a minute is refused with 429 and Retry-After; the window rolls forward. | [`velocityLimitRefusesThePaymentAfterTheNth`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`velocityWindowRollsForward`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| A payment that would take the last 24 hours over the daily limit is refused with 422; exactly the limit is allowed. | [`dailyLimitRefusesAPaymentThatWouldExceedIt`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`aSinglePaymentAboveTheDailyLimitIsRefused`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`dailyWindowIsRolling24Hours`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| The limits hold under concurrent requests: 200 at once against a limit of 10 gives exactly 10 payments, for each limit and for both together with the balance. | [`velocityLimitHoldsUnderConcurrentRequests`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`dailyLimitHoldsUnderConcurrentRequests`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`bothLimitsAndTheBalanceHoldTogetherUnderConcurrency`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| Limits are per account, only limit sending, and a refusal stores nothing. | [`limitsArePerAccountAndOnlyLimitSending`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java), [`aRefusalStoresNothingAndTheSameRequestMaySucceedLater`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |
| An account can't raise its own limits above the service's. | [`anAccountCannotRaiseItsLimitsAboveTheService`](../ledger-service/src/test/java/com/dennyroy/ledger_service/limits/SendingLimitsTests.java) |

The Docker Compose stack raises both limits, because the crash harness sends
hundreds of payments a minute from each account. Run it with
`LEDGER_LIMITS_PAYMENTS_PER_MINUTE=30 LEDGER_LIMITS_DAILY_SEND_CENTS=1000000`
to get the real ones.

## Metrics

The ledger publishes its metrics at `/actuator/prometheus` (Prometheus text
format) and `/actuator/metrics` (JSON), for any client with the
`metrics:read` scope, such as the `monitoring` client (Step 31,
[D27](decisions.md)). `/actuator/health` stays public.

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
| Every outcome is counted with its reason, and every request is timed. | [`everyOutcomeIsCountedWithItsReason`](../ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |
| p50/p95/p99 can be read straight from the endpoint, with no Prometheus server. | [`latencyPercentilesAreReadableFromThePrometheusEndpoint`](../ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |
| The backlog gauge counts unpublished events and the age of the oldest. | [`backlogCountsUnpublishedEvents`](../ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/OutboxMetricsTests.java) |
| Metrics need `metrics:read`, and that scope allows nothing else. | [`metricsNeedTheMetricsScopeAndHealthStaysPublic`](../ledger-service/src/test/java/com/dennyroy/ledger_service/metrics/MetricsTests.java) |

```bash
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=monitoring \
  -d client_secret=monitoring-dev-secret \
  localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -s localhost:8080/actuator/prometheus -H "Authorization: Bearer $TOKEN" | grep '^ledger_'
cd harness && .venv/bin/python -m harness metrics --duration 60
```

## Load test and the bottleneck

Throughput and p99 latency as concurrency doubles from 1 to 256 closed-loop
clients (Step 32, [D28](decisions.md)). Each level is a 3 s warm-up and
12 s of measurement, after 10 s of unmeasured load that warms up the JVM.
Two scenarios: **spread**, payments between random pairs of 1,000 accounts;
and **hot account**, where 90% of payments go to one account.

![Throughput and p99 latency against concurrency](load-test.svg)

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
  measurement-only [patch](../harness/results/step32-bench/experiment-no-audit.patch),
  never committed), the advisory waits disappear and the ceiling rises 32%
  to 3,930/s. The top wait then becomes `LWLock:WALWrite`: the write-ahead-log
  flush itself, the next limit.

**The hot account has a lower ceiling** for a different lock. Every payment
locks its receiver's row (D15) and holds the lock until commit, including
the wait for the audit lock. So hot-account payments queue on that one row:
`Lock:tuple` and `Lock:transactionid` account for about 8 of the 10 busy
connections, and CPU falls to about one core each.

Raw data, one row per level with all the evidence columns:
[`step32-bench/bench.csv`](../harness/results/step32-bench/bench.csv),
[`step32-pool40/bench.csv`](../harness/results/step32-pool40/bench.csv),
[`step32-no-audit/bench.csv`](../harness/results/step32-no-audit/bench.csv).
Rerun it with:

```bash
cd harness
.venv/bin/python -m harness bench --name my-bench               # both scenarios, 1..256 clients (~13 min)
LEDGER_DB_POOL_SIZE=40 .venv/bin/python -m harness bench --name my-pool40 --scenario spread --levels 16,32,64,128
.venv/bin/python -m harness chart results/my-bench/bench.csv --out my-bench.svg
```
