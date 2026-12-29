package com.dennyroy.notification_service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes PaymentCompleted events and "sends" (records) a notification to
 * the receiving account, exactly once per event (Step 21, D18).
 *
 * The same event can arrive more than once. Kafka redelivers it if the
 * process dies after handling it but before the offset commit, and the
 * ledger's outbox relay resends it if it dies after Kafka's ack but before
 * marking it published. Both copies carry the same eventId. So each event is
 * handled in one database transaction that first records its eventId in
 * processed_events and then writes the notification. A repeat finds the
 * eventId already there and writes nothing.
 */
@Component
public class PaymentCompletedListener {

    public static final String TOPIC = "payment-completed";

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletedListener.class);

    private final NotificationRepository notifications;
    private final ProcessedEventRepository processed;
    private final TransactionTemplate tx;
    private final JsonMapper json;

    public PaymentCompletedListener(
            NotificationRepository notifications,
            ProcessedEventRepository processed,
            TransactionTemplate tx,
            JsonMapper json) {
        this.notifications = notifications;
        this.processed = processed;
        this.tx = tx;
        this.json = json;
    }

    @KafkaListener(topics = TOPIC)
    void onPaymentCompleted(String value) {
        PaymentCompletedEvent event = json.readValue(value, PaymentCompletedEvent.class);
        String message = "Account %d received %s from account %d (payment %d)".formatted(
                event.toAccountId(), formatCents(event.amount()), event.fromAccountId(), event.paymentId());

        boolean firstTime = Boolean.TRUE.equals(tx.execute(status -> {
            if (!processed.markProcessed(event.eventId())) {
                return false;                       // seen before: no side effect
            }
            notifications.insert(event, message);   // same transaction as the marker
            return true;
        }));

        // Kafka's offset is committed after this returns. If we die before
        // that, the event comes back and the marker makes it a no-op.
        if (firstTime) {
            log.info("Notification sent: {}", message);
        } else {
            log.info("Skipped duplicate event {} for payment {}", event.eventId(), event.paymentId());
        }
    }

    static String formatCents(long cents) {
        return "$%d.%02d".formatted(cents / 100, cents % 100);
    }
}
