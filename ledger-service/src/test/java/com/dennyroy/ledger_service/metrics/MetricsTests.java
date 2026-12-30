package com.dennyroy.ledger_service.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.security.TestTokens;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Step 31: the payment, outbox and reconciliation metrics (D27), read both
 * from the registry and over HTTP the way a scraper reads them.
 */
class MetricsTests extends IntegrationTestSupport {

    private static final AtomicLong SEQ = new AtomicLong();

    @Autowired
    MeterRegistry registry;

    private double payments(String outcome, String reason) {
        return registry.get(PaymentMetrics.PAYMENTS).tag("outcome", outcome).tag("reason", reason).counter().count();
    }

    private long latencyCount() {
        return registry.get(PaymentMetrics.LATENCY).timer().count();
    }

    private static String newRequestId() {
        return "metrics-" + System.nanoTime() + "-" + SEQ.incrementAndGet();
    }

    private ResponseEntity<Map<String, Object>> pay(String requestId, long from, long to, long amount) {
        return post("/payments", Map.of("requestId", requestId, "fromAccountId", from, "toAccountId", to,
                "amount", amount));
    }

    private long accountWithLimits(long balance, Long daily, Integer perMinute) {
        var body = new HashMap<String, Object>();
        body.put("openingBalance", balance);
        body.put("dailySendLimit", daily);
        body.put("paymentsPerMinute", perMinute);
        return ((Number) post("/accounts", body).getBody().get("id")).longValue();
    }

    private String text(String path, String token) {
        var request = http.get().uri(path);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return request.retrieve().body(String.class);
    }

    private int status(String path, String token) {
        var request = http.get().uri(path);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return request.retrieve().toBodilessEntity().getStatusCode().value();
    }

    @Test
    void everyOutcomeIsCountedWithItsReason() {
        long from = createAccount(1_000);
        long to = createAccount(0);
        long velocity = accountWithLimits(1_000, null, 1);
        long daily = accountWithLimits(1_000, 100L, null);
        long someoneElses = createAccountAs("another-client", 1_000);

        Map<String, Double> before = new HashMap<>();
        String[][] series = {{"completed", "none"}, {"replayed", "none"}, {"rejected", "insufficient_funds"},
                {"rejected", "velocity_limit"}, {"rejected", "daily_limit"}, {"rejected", "not_account_owner"},
                {"rejected", "account_not_found"}, {"rejected", "idempotency_key_reused"},
                {"rejected", "invalid_payment"}, {"failed", "error"}};
        for (String[] s : series) {
            before.put(s[0] + "/" + s[1], payments(s[0], s[1]));
        }
        long latencyBefore = latencyCount();

        String paid = newRequestId();
        assertThat(pay(paid, from, to, 10).getStatusCode().value()).isEqualTo(201);       // completed
        assertThat(pay(paid, from, to, 10).getStatusCode().value()).isEqualTo(201);       // replayed
        assertThat(pay(paid, from, to, 11).getStatusCode().value()).isEqualTo(422);       // key reused
        assertThat(pay(newRequestId(), from, to, 5_000).getStatusCode().value()).isEqualTo(422); // funds
        pay(newRequestId(), velocity, to, 1);
        assertThat(pay(newRequestId(), velocity, to, 1).getStatusCode().value()).isEqualTo(429); // velocity
        assertThat(pay(newRequestId(), daily, to, 101).getStatusCode().value()).isEqualTo(422);  // daily
        assertThat(pay(newRequestId(), someoneElses, to, 1).getStatusCode().value()).isEqualTo(403);
        assertThat(pay(newRequestId(), from, 999_999_999L, 1).getStatusCode().value()).isEqualTo(404);
        assertThat(pay(newRequestId(), from, from, 1).getStatusCode().value()).isEqualTo(400);

        Map<String, Double> expectedDelta = Map.of(
                "completed/none", 2.0,   // the first payment, and the velocity account's first
                "replayed/none", 1.0,
                "rejected/insufficient_funds", 1.0,
                "rejected/velocity_limit", 1.0,
                "rejected/daily_limit", 1.0,
                "rejected/not_account_owner", 1.0,
                "rejected/account_not_found", 1.0,
                "rejected/idempotency_key_reused", 1.0,
                "rejected/invalid_payment", 1.0,
                "failed/error", 0.0);

        for (String[] s : series) {
            String key = s[0] + "/" + s[1];
            assertThat(payments(s[0], s[1]) - before.get(key)).as(key).isEqualTo(expectedDelta.get(key));
        }
        // Every one of those 10 requests was timed, whatever its outcome.
        assertThat(latencyCount() - latencyBefore).isEqualTo(10);
    }

    @Test
    void latencyPercentilesAreReadableFromThePrometheusEndpoint() {
        long from = createAccount(1_000);
        long to = createAccount(0);
        for (int i = 0; i < 20; i++) {
            pay(newRequestId(), from, to, 1);
        }
        String body = text("/actuator/prometheus", TestTokens.forClient(TEST_CLIENT));
        for (String q : new String[] {"0.5", "0.95", "0.99"}) {
            String prefix = "ledger_payment_latency_seconds{application=\"ledger-service\",quantile=\"" + q + "\"} ";
            String line = body.lines().filter(l -> l.startsWith(prefix)).findFirst().orElseThrow(
                    () -> new AssertionError("no " + prefix + " in /actuator/prometheus"));
            double seconds = Double.parseDouble(line.substring(prefix.length()));
            assertThat(seconds).as("p" + q).isGreaterThan(0).isLessThan(10);
        }
        // The count and total are also on /actuator/metrics.
        var timer = get("/actuator/metrics/" + PaymentMetrics.LATENCY).getBody();
        assertThat(timer.get("baseUnit")).isEqualTo("seconds");
    }

    @Test
    void prometheusEndpointHasEveryLedgerMetric() {
        long from = createAccount(1_000);
        pay(newRequestId(), from, createAccount(0), 1);

        String body = text("/actuator/prometheus", TestTokens.forClient(TEST_CLIENT));

        assertThat(body)
                .contains("ledger_payments_total{application=\"ledger-service\",outcome=\"completed\",reason=\"none\"}")
                .contains("outcome=\"rejected\",reason=\"velocity_limit\"}")
                .contains("ledger_payment_latency_seconds{application=\"ledger-service\",quantile=\"0.99\"}")
                .contains("ledger_outbox_backlog_events{")
                .contains("ledger_outbox_oldest_age_seconds{")
                .contains("ledger_outbox_published_events_total{")
                .contains("ledger_outbox_relay_failures_total{")
                .contains("ledger_reconciliation_mismatches{")
                .contains("http_server_requests_seconds_bucket{")
                .contains("uri=\"/payments\"");
    }

    @Test
    void relayCountsWhatItPublishes() throws Exception {
        double before = registry.get("ledger.outbox.published").counter().count();
        long from = createAccount(1_000);
        pay(newRequestId(), from, createAccount(0), 1);

        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (registry.get("ledger.outbox.published").counter().count() < before + 1
                && Instant.now().isBefore(deadline)) {
            Thread.sleep(20);
        }
        assertThat(registry.get("ledger.outbox.published").counter().count()).isGreaterThanOrEqualTo(before + 1);
    }

    @Test
    void reconciliationGaugeShowsTheLatestRun() {
        post("/reconciliation/runs", Map.of());
        assertThat(registry.get("ledger.reconciliation.mismatches").gauge().value()).isZero();
    }

    @Test
    void metricsNeedTheMetricsScopeAndHealthStaysPublic() {
        String noMetricsScope = TestTokens.token(TEST_CLIENT)
                .scopes(TestTokens.PAYMENTS_WRITE, TestTokens.ACCOUNTS_READ, TestTokens.AUDIT_READ).encode();
        String metricsOnly = TestTokens.token("monitoring").scopes(TestTokens.METRICS_READ).encode();

        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics",
                "/actuator/metrics/" + PaymentMetrics.LATENCY}) {
            assertThat(status(path, null)).as(path + " without a token").isEqualTo(401);
            assertThat(status(path, noMetricsScope)).as(path + " without metrics:read").isEqualTo(403);
            assertThat(status(path, metricsOnly)).as(path + " with metrics:read").isEqualTo(200);
        }
        // metrics:read reads metrics and nothing else.
        assertThat(postWithToken("/payments", Map.of(), metricsOnly).getStatusCode().value()).isEqualTo(403);
        // Other actuator endpoints are neither exposed nor allowed.
        assertThat(status("/actuator/env", metricsOnly)).isEqualTo(403);
        assertThat(status("/actuator/health", null)).isEqualTo(200);
    }
}
