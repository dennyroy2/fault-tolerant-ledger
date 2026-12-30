package com.dennyroy.ledger_service.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.IntegrationTestSupport;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Step 31: the outbox gauges read the database. Each test adds unpublished
 * rows inside its own transaction, which is rolled back afterwards. The
 * relay can't see uncommitted rows, so they stay unpublished while the
 * gauges, read on the test's own connection, see them.
 */
@Transactional
class OutboxMetricsTests extends IntegrationTestSupport {

    @Autowired
    MeterRegistry registry;

    @Autowired
    JdbcClient jdbc;

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private long anyPaymentId() {
        long from = createAccount(100);
        var body = post("/payments", Map.of("requestId", "outbox-metrics-" + UUID.randomUUID(),
                "fromAccountId", from, "toAccountId", createAccount(0), "amount", 1)).getBody();
        return ((Number) body.get("id")).longValue();
    }

    private void addUnpublished(long paymentId, String age) {
        jdbc.sql("""
                INSERT INTO outbox (event_id, topic, message_key, payload, payment_id, created_at)
                VALUES (:id, 'payment-completed', 'k', '{}', :payment, clock_timestamp() - CAST(:age AS interval))
                """)
                .param("id", UUID.randomUUID())
                .param("payment", paymentId)
                .param("age", age)
                .update();
    }

    @Test
    void backlogCountsUnpublishedEvents() {
        long payment = anyPaymentId();
        // Committed events from other tests are published within
        // milliseconds; wait until none are left so the count is exact.
        long deadline = System.currentTimeMillis() + 10_000;
        while (gauge("ledger.outbox.backlog") > 0 && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(gauge("ledger.outbox.backlog")).isZero();
        assertThat(gauge("ledger.outbox.oldest.age")).isZero();

        addUnpublished(payment, "90 seconds");
        addUnpublished(payment, "10 seconds");
        addUnpublished(payment, "1 second");

        assertThat(gauge("ledger.outbox.backlog")).isEqualTo(3);
        assertThat(gauge("ledger.outbox.oldest.age")).isBetween(90.0, 100.0);
    }
}
