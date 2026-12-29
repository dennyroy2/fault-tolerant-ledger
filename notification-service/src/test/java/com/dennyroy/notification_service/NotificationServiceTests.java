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

    /** Publishes an event with an explicit Kafka key (the key picks the partition). */
    private void publish(PaymentCompletedEvent event, String key) throws Exception {
        kafka.send(PaymentCompletedListener.TOPIC, key, json.writeValueAsString(event)).get();
    }

    private int processedMarkersFor(UUID eventId) {
        return jdbc.sql("SELECT count(*) FROM notification.processed_events WHERE event_id = :e")
                .param("e", eventId)
                .query(Integer.class)
                .single();
    }

    /**
     * Step 21 (was v1FlawDuplicateDeliveryCreatesDuplicateNotification, which
     * expected 2): the same event delivered three times produces exactly one
     * notification.
     *
     * To know the duplicates have been consumed (rather than just "not yet"),
     * a sentinel event is sent afterwards with the same Kafka key. Same key
     * means same partition, and a partition is consumed in order, so once the
     * sentinel's notification exists, every copy before it has been handled.
     */
    @Test
    void duplicateDeliveriesOfAnEventCreateExactlyOneNotification() throws Exception {
        var event = newEvent(500);
        String key = Long.toString(event.paymentId());

        publish(event, key);
        publish(event, key);
        publish(event, key);
        var sentinel = newEvent(1);
        publish(sentinel, key);

        await().atMost(Duration.ofSeconds(20)).until(() -> notificationsFor(sentinel.paymentId()) == 1);
        assertThat(notificationsFor(event.paymentId())).isEqualTo(1);
        assertThat(processedMarkersFor(event.eventId())).isEqualTo(1);
    }

    @Test
    void manyEventsEachDeliveredSeveralTimesInterleaved() throws Exception {
        // 30 events, each sent 3 times in the order e1 e2 ... e30 e1 e2 ...,
        // all on one key (one partition), followed by a sentinel.
        String key = "interleaved-" + UUID.randomUUID();
        var events = new java.util.ArrayList<PaymentCompletedEvent>();
        for (int i = 0; i < 30; i++) {
            events.add(newEvent(100 + i));
        }
        for (int round = 0; round < 3; round++) {
            for (var e : events) {
                publish(e, key);
            }
        }
        var sentinel = newEvent(1);
        publish(sentinel, key);

        await().atMost(Duration.ofSeconds(30)).until(() -> notificationsFor(sentinel.paymentId()) == 1);
        assertThat(events).allSatisfy(e -> assertThat(notificationsFor(e.paymentId())).isEqualTo(1));
    }

    @Test
    void sameContentWithANewEventIdIsANewNotification() throws Exception {
        // Dedupe is on eventId, not on payload: a genuinely new event is
        // handled even if it looks identical to an old one.
        var first = newEvent(700);
        var second = new PaymentCompletedEvent(UUID.randomUUID(), first.paymentId(), first.requestId(),
                first.fromAccountId(), first.toAccountId(), first.amount(), first.completedAt());
        String key = Long.toString(first.paymentId());

        publish(first, key);
        publish(second, key);

        await().atMost(Duration.ofSeconds(20)).until(() -> notificationsFor(first.paymentId()) == 2);
    }
}
