package com.dennyroy.ledger_service.limits;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;

/**
 * Step 30: the daily and velocity sending limits (D26).
 *
 * The service-wide limits are set very high for the test run
 * ({@link IntegrationTestSupport}), so each test opens accounts with low
 * limits of their own. Windows are rolled forward by moving a test
 * account's own payments back in time, not by waiting.
 */
class SendingLimitsTests extends IntegrationTestSupport {

    private static final AtomicLong SEQ = new AtomicLong();

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerInvariants invariants;

    private long account(long openingBalance, Long dailySendLimit, Integer paymentsPerMinute) {
        var body = new HashMap<String, Object>();
        body.put("openingBalance", openingBalance);
        body.put("dailySendLimit", dailySendLimit);
        body.put("paymentsPerMinute", paymentsPerMinute);
        var response = post("/accounts", body);
        assertThat(response.getStatusCode().value()).as(response.toString()).isEqualTo(201);
        return ((Number) response.getBody().get("id")).longValue();
    }

    private static String newRequestId() {
        return "limits-" + System.nanoTime() + "-" + SEQ.incrementAndGet();
    }

    private ResponseEntity<Map<String, Object>> pay(String requestId, long from, long to, long amount) {
        return post("/payments", Map.of("requestId", requestId, "fromAccountId", from, "toAccountId", to,
                "amount", amount));
    }

    private ResponseEntity<Map<String, Object>> pay(long from, long to, long amount) {
        return pay(newRequestId(), from, to, amount);
    }

    /** Moves every payment sent from {@code account} {@code interval} into the past. */
    private void backdate(long account, String interval) {
        jdbc.sql("UPDATE payments SET created_at = created_at - CAST(:interval AS interval) WHERE from_account_id = :id")
                .param("interval", interval)
                .param("id", account)
                .update();
    }

    private long paymentsFrom(long account) {
        return jdbc.sql("SELECT count(*) FROM payments WHERE from_account_id = :id")
                .param("id", account).query(Long.class).single();
    }

    // ---- velocity ---------------------------------------------------------

    @Test
    void velocityLimitRefusesThePaymentAfterTheNth() {
        long from = account(10_000, null, 3);
        long to = account(0, null, null);

        for (int i = 0; i < 3; i++) {
            assertThat(pay(from, to, 10).getStatusCode().value()).isEqualTo(201);
        }
        var refused = pay(from, to, 10);

        assertThat(refused.getStatusCode().value()).isEqualTo(429);
        assertThat(refused.getBody())
                .containsEntry("type", "https://ledger.example/problems/velocity-limit-exceeded")
                .containsEntry("limit", 3)
                .containsEntry("paymentsLastMinute", 3);
        // Retry-After: seconds until the first payment is a minute old.
        long retryAfter = Long.parseLong(refused.getHeaders().getFirst("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 60L);
        assertThat(balanceOf(from)).isEqualTo(10_000 - 30);
        assertThat(paymentsFrom(from)).isEqualTo(3);
    }

    @Test
    void velocityWindowRollsForward() {
        long from = account(10_000, null, 2);
        long to = account(0, null, null);
        pay(from, to, 10);
        pay(from, to, 10);
        assertThat(pay(from, to, 10).getStatusCode().value()).isEqualTo(429);

        // 61 seconds later both payments have left the minute.
        backdate(from, "61 seconds");
        assertThat(pay(from, to, 10).getStatusCode().value()).isEqualTo(201);
        assertThat(pay(from, to, 10).getStatusCode().value()).isEqualTo(201);
        assertThat(pay(from, to, 10).getStatusCode().value()).isEqualTo(429);
    }

    // ---- daily ------------------------------------------------------------

    @Test
    void dailyLimitRefusesAPaymentThatWouldExceedIt() {
        long from = account(10_000, 1_000L, null);
        long to = account(0, null, null);

        assertThat(pay(from, to, 600).getStatusCode().value()).isEqualTo(201);
        var refused = pay(from, to, 401);
        assertThat(refused.getStatusCode().value()).isEqualTo(422);
        assertThat(refused.getBody())
                .containsEntry("type", "https://ledger.example/problems/daily-limit-exceeded")
                .containsEntry("limit", 1_000)
                .containsEntry("sentLast24Hours", 600);

        // Exactly up to the limit is allowed; one cent more is not.
        assertThat(pay(from, to, 400).getStatusCode().value()).isEqualTo(201);
        assertThat(pay(from, to, 1).getStatusCode().value()).isEqualTo(422);
        assertThat(balanceOf(from)).isEqualTo(9_000);
    }

    @Test
    void aSinglePaymentAboveTheDailyLimitIsRefused() {
        long from = account(10_000, 1_000L, null);
        long to = account(0, null, null);
        assertThat(pay(from, to, 1_001).getStatusCode().value()).isEqualTo(422);
        assertThat(balanceOf(from)).isEqualTo(10_000);
    }

    @Test
    void dailyWindowIsRolling24Hours() {
        long from = account(10_000, 1_000L, null);
        long to = account(0, null, null);
        pay(from, to, 1_000);

        // 23 hours later it still counts.
        backdate(from, "23 hours");
        assertThat(pay(from, to, 1).getStatusCode().value()).isEqualTo(422);
        // 24 hours and a second later it doesn't.
        backdate(from, "1 hour 1 second");
        assertThat(pay(from, to, 1_000).getStatusCode().value()).isEqualTo(201);
    }

    // ---- scope ------------------------------------------------------------

    @Test
    void limitsArePerAccountAndOnlyLimitSending() {
        long limited = account(10_000, null, 1);
        long other = account(10_000, null, 1);
        long to = account(0, null, null);

        assertThat(pay(limited, to, 10).getStatusCode().value()).isEqualTo(201);
        assertThat(pay(limited, to, 10).getStatusCode().value()).isEqualTo(429);
        // Another account of the same owner has its own allowance...
        assertThat(pay(other, to, 10).getStatusCode().value()).isEqualTo(201);
        // ...and the limited account can still receive (twice in the minute).
        assertThat(pay(to, limited, 5).getStatusCode().value()).isEqualTo(201);
        assertThat(pay(to, limited, 5).getStatusCode().value()).isEqualTo(201);
        assertThat(balanceOf(limited)).isEqualTo(10_000);
    }

    @Test
    void aRefusalStoresNothingAndTheSameRequestMaySucceedLater() {
        long from = account(10_000, null, 1);
        long to = account(0, null, null);
        pay(from, to, 10);

        String requestId = newRequestId();
        assertThat(pay(requestId, from, to, 10).getStatusCode().value()).isEqualTo(429);
        // Rolled back: no payment, no idempotency key, no audit entry.
        long keys = jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE request_id = :r")
                .param("r", requestId).query(Long.class).single();
        assertThat(keys).isZero();
        assertThat(paymentsFrom(from)).isEqualTo(1);

        // A retry of the same request once the window has moved is paid for
        // real (it is not a replay of the refusal).
        backdate(from, "61 seconds");
        var retried = pay(requestId, from, to, 10);
        assertThat(retried.getStatusCode().value()).isEqualTo(201);
        assertThat(retried.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(balanceOf(from)).isEqualTo(10_000 - 20);
    }

    // ---- concurrency ------------------------------------------------------

    /** Fires {@code n} payments of {@code amount} from one account, all released at once from 20 threads. */
    private Map<Integer, Integer> fireConcurrently(int n, long from, long to, long amount) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            for (int i = 0; i < n; i++) {
                String requestId = newRequestId();
                results.add(pool.submit(() -> {
                    start.await();
                    return pay(requestId, from, to, amount).getStatusCode().value();
                }));
            }
            start.countDown();
        }
        Map<Integer, Integer> statuses = new HashMap<>();
        for (Future<Integer> result : results) {
            statuses.merge(result.get(), 1, Integer::sum);
        }
        return statuses;
    }

    @Test
    void velocityLimitHoldsUnderConcurrentRequests() throws Exception {
        long from = account(100_000, null, 10);
        long to = account(0, null, null);

        var statuses = fireConcurrently(200, from, to, 1);

        // Exactly 10 get through, whatever the interleaving; nothing errors.
        assertThat(statuses).containsOnlyKeys(201, 429);
        assertThat(statuses.get(201)).isEqualTo(10);
        assertThat(statuses.get(429)).isEqualTo(190);
        assertThat(paymentsFrom(from)).isEqualTo(10);
        assertThat(balanceOf(from)).isEqualTo(100_000 - 10);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void dailyLimitHoldsUnderConcurrentRequests() throws Exception {
        // Enough money for all 200, but the limit allows 10 of them.
        long from = account(100_000, 1_000L, null);
        long to = account(0, null, null);

        var statuses = fireConcurrently(200, from, to, 100);

        assertThat(statuses).containsOnlyKeys(201, 422);
        assertThat(statuses.get(201)).isEqualTo(10);
        assertThat(statuses.get(422)).isEqualTo(190);
        long sent = jdbc.sql("SELECT sum(amount) FROM payments WHERE from_account_id = :id")
                .param("id", from).query(Long.class).single();
        assertThat(sent).isEqualTo(1_000);
        assertThat(balanceOf(to)).isEqualTo(1_000);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void bothLimitsAndTheBalanceHoldTogetherUnderConcurrency() throws Exception {
        // Balance allows 8 payments of 100, the daily limit 6, velocity 7:
        // the daily limit is the tightest, so exactly 6 succeed.
        long from = account(800, 600L, 7);
        long to = account(0, null, null);

        var statuses = fireConcurrently(100, from, to, 100);

        assertThat(statuses.get(201)).isEqualTo(6);
        assertThat(statuses.getOrDefault(201, 0) + statuses.getOrDefault(422, 0)
                + statuses.getOrDefault(429, 0)).isEqualTo(100);
        assertThat(balanceOf(from)).isEqualTo(200);
        assertThat(invariants.violations()).isEmpty();
    }

    // ---- opening accounts with limits -------------------------------------

    @Test
    void anAccountShowsTheLimitsThatApplyToIt() {
        var own = get("/accounts/" + account(0, 5_000L, 4)).getBody();
        assertThat(own).containsEntry("dailySendLimit", 5_000).containsEntry("paymentsPerMinute", 4);

        var defaults = get("/accounts/" + account(0, null, null)).getBody();
        assertThat(((Number) defaults.get("dailySendLimit")).longValue()).isEqualTo(SERVICE_DAILY_SEND_CENTS);
        assertThat(defaults).containsEntry("paymentsPerMinute", SERVICE_PAYMENTS_PER_MINUTE);
    }

    @Test
    void anAccountCannotRaiseItsLimitsAboveTheService() {
        var body = new HashMap<String, Object>();
        body.put("openingBalance", 0);
        body.put("paymentsPerMinute", SERVICE_PAYMENTS_PER_MINUTE + 1);
        var response = post("/accounts", body);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody())
                .containsEntry("type", "https://ledger.example/problems/validation-failed")
                .containsEntry("detail", "Invalid value for: paymentsPerMinute");

        body.remove("paymentsPerMinute");
        body.put("dailySendLimit", SERVICE_DAILY_SEND_CENTS + 1);
        assertThat(post("/accounts", body).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void limitsMustBePositive() {
        for (var field : List.of("dailySendLimit", "paymentsPerMinute")) {
            var response = post("/accounts", Map.of("openingBalance", 0, field, 0));
            assertThat(response.getStatusCode().value()).as(field).isEqualTo(400);
            assertThat(response.getBody()).containsEntry("detail", "Invalid value for: " + field);
        }
    }
}
