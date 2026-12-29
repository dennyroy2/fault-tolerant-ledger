package com.dennyroy.notification_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class NotificationServiceTests {

    private static final AtomicLong PAYMENT_IDS = new AtomicLong(1_000);

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    private PaymentCompletedEvent newEvent(long amount) {
        return new PaymentCompletedEvent(
                UUID.randomUUID(), PAYMENT_IDS.incrementAndGet(), "req-1", 1, 2, amount, OffsetDateTime.now());
    }

    private void publish(PaymentCompletedEvent event) throws Exception {
        kafka.send(PaymentCompletedListener.TOPIC, Long.toString(event.paymentId()), json.writeValueAsString(event))
                .get();
    }

    private int notificationsFor(long paymentId) {
        return jdbc.sql("SELECT count(*) FROM notification.notifications WHERE payment_id = :p")
                .param("p", paymentId)
                .query(Integer.class)
                .single();
    }

    @Test
    void migrationCreatesNotificationsTableInItsOwnSchema() {
        var schema = jdbc.sql("""
                        SELECT table_schema FROM information_schema.tables
                        WHERE table_name = 'notifications'
                        """)
                .query(String.class)
                .single();

        assertThat(schema).isEqualTo("notification");
    }

    @Test
    void storesOneNotificationPerPaymentCompletedEvent() throws Exception {
        var event = newEvent(1_234);

        publish(event);

        await().atMost(Duration.ofSeconds(20)).until(() -> notificationsFor(event.paymentId()) == 1);

        var row = jdbc.sql("""
                        SELECT event_id, recipient_account_id, amount, message
                        FROM notification.notifications WHERE payment_id = :p
                        """)
                .param("p", event.paymentId())
                .query((rs, n) -> new Object[] {
                        rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getString(4) })
                .single();
        assertThat(row[0]).isEqualTo(event.eventId());
        assertThat(row[1]).isEqualTo(2L);
        assertThat(row[2]).isEqualTo(1_234L);
        assertThat((String) row[3]).contains("received $12.34 from account 1");
    }

    /**
     * Documents the v1 flaw instead of hiding it: the same event delivered
     * twice produces two notifications (invariant 7 broken). Step 21 flips this
     * assertion to exactly one.
     */
    @Test
    void v1FlawDuplicateDeliveryCreatesDuplicateNotification() throws Exception {
        var event = newEvent(500);

        publish(event);
        publish(event);

        await().atMost(Duration.ofSeconds(20)).until(() -> notificationsFor(event.paymentId()) == 2);
    }
}
