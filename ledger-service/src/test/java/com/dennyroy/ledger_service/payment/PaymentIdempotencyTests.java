package com.dennyroy.ledger_service.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;

/**
 * Step 19: a (client, requestId) moves money at most once, and every repeat
 * gets the same response. Against v1 (requestId ignored) every repeat here
 * would have been a new payment.
 */
class PaymentIdempotencyTests extends IntegrationTestSupport {

    private static final int REPEATS = 100;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    PaymentEventsReader events;

    private static Map<String, Object> payment(String requestId, long from, long to, long amount) {
        var body = new HashMap<String, Object>();
        body.put("requestId", requestId);
        body.put("fromAccountId", from);
        body.put("toAccountId", to);
        body.put("amount", amount);
        return body;
    }

    private static String uniqueId(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private long paymentRowsFor(String requestId) {
        return jdbc.sql("SELECT count(*) FROM payments WHERE request_id = :r")
                .param("r", requestId).query(Long.class).single();
    }

    private static boolean replayed(ResponseEntity<?> response) {
        return "true".equals(response.getHeaders().getFirst(PaymentController.REPLAYED_HEADER));
    }

    @Test
    void sameRequestSentOneHundredTimesInARowMovesMoneyOnce() {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);
        String requestId = uniqueId("seq");
        var body = payment(requestId, a, b, 2_500);

        var first = post("/payments", body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replayed(first)).isFalse();

        for (int i = 1; i < REPEATS; i++) {
            var repeat = post("/payments", body);
            assertThat(repeat.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(repeat.getBody()).isEqualTo(first.getBody());
            assertThat(repeat.getHeaders().getLocation()).isEqualTo(first.getHeaders().getLocation());
            assertThat(replayed(repeat)).isTrue();
        }

        assertThat(balanceOf(a)).isEqualTo(7_500);
        assertThat(balanceOf(b)).isEqualTo(2_500);
        assertThat(paymentRowsFor(requestId)).isEqualTo(1);
        long paymentId = ((Number) first.getBody().get("id")).longValue();
        assertThat(events.eventsFor(paymentId, Duration.ofSeconds(15))).hasSize(1);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void sameRequestSentOneHundredTimesAtOnceMovesMoneyOnce() throws Exception {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);
        String requestId = uniqueId("par");
        var body = payment(requestId, a, b, 2_500);

        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<Map<String, Object>>>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(REPEATS)) {
            for (int i = 0; i < REPEATS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return post("/payments", body);
                }));
            }
            start.countDown();
        }
        List<ResponseEntity<Map<String, Object>>> responses = new ArrayList<>();
        for (var f : futures) {
            responses.add(f.get());
        }

        // All 100 get 201 with the identical body (same payment id), and
        // exactly one of them actually made the payment.
        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED));
        assertThat(responses).extracting(ResponseEntity::getBody).containsOnly(responses.get(0).getBody());
        assertThat(responses.stream().filter(r -> !replayed(r)).count()).isEqualTo(1);

        assertThat(balanceOf(a)).isEqualTo(7_500);
        assertThat(balanceOf(b)).isEqualTo(2_500);
        assertThat(paymentRowsFor(requestId)).isEqualTo(1);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void insufficientFundsResultIsStoredAndReplayed() {
        long a = createAccount("a", 100);
        long b = createAccount("b", 0);
        long topUp = createAccount("top-up", 1_000);
        String requestId = uniqueId("broke");

        var first = post("/payments", payment(requestId, a, b, 500));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);

        // The account can now afford it, but a retry of the SAME request still
        // gets the original answer. A new request id is a new payment.
        assertThat(post("/payments", payment(uniqueId("fund"), topUp, a, 1_000)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        var retry = post("/payments", payment(requestId, a, b, 500));
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(retry.getBody()).isEqualTo(first.getBody());
        assertThat(replayed(retry)).isTrue();
        assertThat(balanceOf(a)).isEqualTo(1_100);
        assertThat(balanceOf(b)).isZero();
    }

    @Test
    void reusingARequestIdForADifferentPaymentIsRejected() {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);
        String requestId = uniqueId("reuse");

        assertThat(post("/payments", payment(requestId, a, b, 100)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var reused = post("/payments", payment(requestId, a, b, 999));

        assertThat(reused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(reused.getBody()).containsEntry("title", "Idempotency key reused");
        assertThat(balanceOf(a)).isEqualTo(9_900);
    }

    @Test
    void differentClientsCanUseTheSameRequestId() {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);
        String requestId = uniqueId("shared");

        var fromClient1 = post("/payments", payment(requestId, a, b, 100), "client-1");
        var fromClient2 = post("/payments", payment(requestId, a, b, 100), "client-2");

        assertThat(fromClient1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(fromClient2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(fromClient2.getBody().get("id")).isNotEqualTo(fromClient1.getBody().get("id"));
        assertThat(balanceOf(b)).isEqualTo(200);
    }

    @Test
    void aRequestThatFailedValidationDoesNotUseUpItsKey() {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);
        String requestId = uniqueId("retry-after-404");

        // Unknown account: the transaction rolls back, key included...
        assertThat(post("/payments", payment(requestId, a, 999_999_999L, 100)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // ...so the key is still free for the corrected request.
        var fixed = post("/payments", payment(requestId, a, b, 100));
        assertThat(fixed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replayed(fixed)).isFalse();
    }

    @Test
    void requestIdAndClientIdAreRequired() {
        long a = createAccount("a", 10_000);
        long b = createAccount("b", 0);

        var noRequestId = payment("x", a, b, 100);
        noRequestId.remove("requestId");
        assertThat(post("/payments", noRequestId).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/payments", payment(" ", a, b, 100)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/payments", payment(uniqueId("anon"), a, b, 100), null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/payments", payment(uniqueId("blank"), a, b, 100), " ").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(balanceOf(a)).isEqualTo(10_000);
    }
}
