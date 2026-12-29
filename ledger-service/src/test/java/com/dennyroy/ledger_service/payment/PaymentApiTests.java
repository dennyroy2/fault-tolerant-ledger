package com.dennyroy.ledger_service.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;

/** POST /payments: one payment's effects, and each rejection case. */
class PaymentApiTests extends IntegrationTestSupport {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PaymentEventsReader events;

    private Map<String, Object> payment(long from, long to, long amount) {
        var body = new HashMap<String, Object>();
        body.put("requestId", "req-" + System.nanoTime());
        body.put("fromAccountId", from);
        body.put("toAccountId", to);
        body.put("amount", amount);
        return body;
    }

    @Test
    void movesMoneyAndWritesTwoLinesSummingToZero() {
        long a = createAccount("client-a", 10_000);
        long b = createAccount("client-b", 0);

        var response = post("/payments", payment(a, b, 2_500));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).containsEntry("status", "COMPLETED").containsEntry("amount", 2_500);
        long paymentId = ((Number) response.getBody().get("id")).longValue();

        assertThat(balanceOf(a)).isEqualTo(7_500);
        assertThat(balanceOf(b)).isEqualTo(2_500);

        var lines = jdbc.sql("SELECT account_id, amount FROM ledger_entries WHERE payment_id = :p ORDER BY amount")
                .param("p", paymentId)
                .query((rs, n) -> Map.of("account", rs.getLong(1), "amount", rs.getLong(2)))
                .list();
        assertThat(lines).containsExactly(
                Map.of("account", a, "amount", -2_500L),
                Map.of("account", b, "amount", 2_500L));
    }

    @Test
    void publishesExactlyOnePaymentCompletedEvent() {
        long a = createAccount("client-a", 1_000);
        long b = createAccount("client-b", 0);

        var response = post("/payments", payment(a, b, 400));
        long paymentId = ((Number) response.getBody().get("id")).longValue();

        var published = events.eventsFor(paymentId, Duration.ofSeconds(15));

        assertThat(published).singleElement().satisfies(event -> {
            assertThat(event.eventId()).isNotNull();
            assertThat(event.fromAccountId()).isEqualTo(a);
            assertThat(event.toAccountId()).isEqualTo(b);
            assertThat(event.amount()).isEqualTo(400);
        });
    }

    @Test
    void rejectsInsufficientFundsAndChangesNothing() {
        long a = createAccount("client-a", 100);
        long b = createAccount("client-b", 0);

        var response = post("/payments", payment(a, b, 101));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(response.getBody())
                .containsEntry("title", "Insufficient funds")
                .containsEntry("type", "https://ledger.example/problems/insufficient-funds");
        assertThat(balanceOf(a)).isEqualTo(100);
        assertThat(balanceOf(b)).isEqualTo(0);
    }

    @Test
    void rejectsZeroAndNegativeAmounts() {
        long a = createAccount("client-a", 100);
        long b = createAccount("client-b", 0);

        assertThat(post("/payments", payment(a, b, 0)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post("/payments", payment(a, b, -50)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(balanceOf(a)).isEqualTo(100);
    }

    @Test
    void rejectsMissingFields() {
        var response = post("/payments", Map.of("fromAccountId", 1, "amount", 10));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsPaymentToSameAccount() {
        long a = createAccount("client-a", 100);

        var response = post("/payments", payment(a, a, 10));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("title", "Invalid payment");
    }

    @Test
    void rejectsUnknownAccount() {
        long a = createAccount("client-a", 100);

        var response = post("/payments", payment(a, 999_999_999L, 10));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(balanceOf(a)).isEqualTo(100);
    }
}
