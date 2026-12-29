package com.dennyroy.notification_service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes PaymentCompleted events and "sends" (records) a notification to
 * the receiving account.
 *
 * v1 flaw (D12): no duplicate check. Spring commits the Kafka offset only
 * *after* this method returns, so if the process dies after the INSERT but
 * before the commit, Kafka redelivers the event and a second notification is
 * stored. The ledger can also publish an event twice. Either way, invariant 7
 * breaks. Fixed by recording processed event IDs in Step 21.
 */
@Component
public class PaymentCompletedListener {

    public static final String TOPIC = "payment-completed";

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletedListener.class);

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public PaymentCompletedListener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @KafkaListener(topics = TOPIC)
    void onPaymentCompleted(String value) {
        PaymentCompletedEvent event = json.readValue(value, PaymentCompletedEvent.class);
        String message = "Account %d received %s from account %d (payment %d)".formatted(
                event.toAccountId(), formatCents(event.amount()), event.fromAccountId(), event.paymentId());

        notifications.insert(event, message);
        log.info("Notification sent: {}", message);
    }

    static String formatCents(long cents) {
        return "$%d.%02d".formatted(cents / 100, cents % 100);
    }
}
