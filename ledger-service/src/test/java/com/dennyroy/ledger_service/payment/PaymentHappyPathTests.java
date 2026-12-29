package com.dennyroy.ledger_service.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;

/**
 * Phase 1 phase test: under normal, one-at-a-time use, v1 looks correct and
 * every invariant holds. (Phase 2's harness shows what happens under
 * concurrency and crashes.)
 */
class PaymentHappyPathTests extends IntegrationTestSupport {

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    PaymentEventsReader events;

    private long pay(long from, long to, long amount) {
        var body = new HashMap<String, Object>();
        body.put("requestId", "req-" + System.nanoTime());
        body.put("fromAccountId", from);
        body.put("toAccountId", to);
        body.put("amount", amount);
        var response = post("/payments", body);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    @Test
    void paymentsBetweenTheSamePairInBothDirections() {
        long a = createAccount("client-a", 1_000);
        long b = createAccount("client-b", 1_000);

        pay(a, b, 300);   // a 700,  b 1300
        pay(b, a, 500);   // a 1200, b 800
        pay(a, b, 1_200); // a 0,    b 2000
        pay(b, a, 2_000); // a 2000, b 0

        assertThat(balanceOf(a)).isEqualTo(2_000);
        assertThat(balanceOf(b)).isEqualTo(0);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void canSpendExactlyTheWholeBalanceButNotOneCentMore() {
        long a = createAccount("client-a", 500);
        long b = createAccount("client-b", 0);

        pay(a, b, 500);
        var overdraft = post("/payments", Map.of("requestId", "r", "fromAccountId", a, "toAccountId", b, "amount", 1));

        assertThat(balanceOf(a)).isZero();
        assertThat(overdraft.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(balanceOf(a)).isZero();
        assertThat(balanceOf(b)).isEqualTo(500);
    }

    @Test
    void sequentialRoundRobinKeepsEveryInvariantAndPublishesOneEventPerPayment() {
        long[] accounts = {
                createAccount("client-a", 10_000),
                createAccount("client-b", 10_000),
                createAccount("client-c", 10_000),
                createAccount("client-d", 10_000) };
        long totalBefore = 40_000;

        Set<Long> paymentIds = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            long from = accounts[i % 4];
            long to = accounts[(i + 1) % 4];
            paymentIds.add(pay(from, to, 100 + i * 7));
        }

        long totalAfter = 0;
        for (long account : accounts) {
            totalAfter += balanceOf(account);
        }
        assertThat(totalAfter).as("money among these accounts is conserved").isEqualTo(totalBefore);
        assertThat(invariants.violations()).isEmpty();

        // Invariant 6 on the happy path: each committed payment has exactly one event.
        var counts = events.countsFor(paymentIds, Duration.ofSeconds(20));
        assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(paymentIds);
        assertThat(counts.values()).allMatch(count -> count == 1);
    }
}
