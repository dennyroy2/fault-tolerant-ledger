package com.dennyroy.ledger_service.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.payment.PaymentEventsReader;

/**
 * Step 20: events go through the transactional outbox. A committed payment
 * always has exactly one outbox row, a rolled-back one never has any, and the
 * relay delivers every row to Kafka even if an earlier attempt didn't finish.
 */
class OutboxTests extends IntegrationTestSupport {

    @Autowired
    JdbcClient jdbc;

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

    private long pay(long from, long to, long amount) {
        var response = post("/payments", payment("outbox-" + System.nanoTime(), from, to, amount));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    private long outboxRows(long paymentId) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE payment_id = :p")
                .param("p", paymentId).query(Long.class).single();
    }

    private long totalOutboxRows() {
        return jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single();
    }

    private UUID outboxEventId(long paymentId) {
        return jdbc.sql("SELECT event_id FROM outbox WHERE payment_id = :p")
                .param("p", paymentId).query(UUID.class).single();
    }

    private boolean published(long paymentId, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            boolean done = jdbc.sql("SELECT published_at IS NOT NULL FROM outbox WHERE payment_id = :p")
                    .param("p", paymentId).query(Boolean.class).single();
            if (done) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    @Test
    void committedPaymentHasOneOutboxRowThatTheRelayPublishes() throws Exception {
        long a = createAccount("a", 1_000);
        long b = createAccount("b", 0);

        long paymentId = pay(a, b, 250);

        // The row is there the moment the 201 is returned: same transaction.
        assertThat(outboxRows(paymentId)).isEqualTo(1);
        assertThat(published(paymentId, Duration.ofSeconds(10))).isTrue();

        // The event on Kafka is the outbox row: same eventId.
        var sent = events.eventsFor(paymentId, Duration.ofSeconds(15));
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).eventId()).isEqualTo(outboxEventId(paymentId));
    }

    @Test
    void rejectedPaymentsAndReplaysAddNoOutboxRows() {
        long a = createAccount("a", 100);
        long b = createAccount("b", 0);
        long before = totalOutboxRows();

        // Refused, rolled back, and replayed requests write no event: no phantoms.
        assertThat(post("/payments", payment("broke-" + System.nanoTime(), a, b, 500)).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(post("/payments", payment("missing-" + System.nanoTime(), a, 999_999_999L, 50)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        var body = payment("once-" + System.nanoTime(), a, b, 50);
        assertThat(post("/payments", body).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post("/payments", body).getStatusCode()).isEqualTo(HttpStatus.CREATED);   // replay

        assertThat(totalOutboxRows()).isEqualTo(before + 1);
    }

    @Test
    void rowLeftUnpublishedByACrashIsSentAgainWithTheSameEventId() throws Exception {
        long a = createAccount("a", 1_000);
        long b = createAccount("b", 0);
        long paymentId = pay(a, b, 100);
        assertThat(published(paymentId, Duration.ofSeconds(10))).isTrue();

        // Simulate a crash after Kafka acknowledged but before published_at
        // was committed: the row looks unsent again.
        jdbc.sql("UPDATE outbox SET published_at = NULL WHERE payment_id = :p").param("p", paymentId).update();

        // The relay sends it again. Nothing is lost, but the event is now on
        // Kafka twice, with the SAME eventId. That's at-least-once delivery,
        // and why the consumer must deduplicate on eventId (Step 21).
        assertThat(published(paymentId, Duration.ofSeconds(10))).isTrue();
        var sent = events.eventsFor(paymentId, Duration.ofSeconds(15));
        assertThat(sent).hasSize(2);
        assertThat(sent).extracting(e -> e.eventId()).containsOnly(outboxEventId(paymentId));
    }
}
