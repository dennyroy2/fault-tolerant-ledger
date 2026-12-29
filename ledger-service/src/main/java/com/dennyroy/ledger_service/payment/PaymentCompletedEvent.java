package com.dennyroy.ledger_service.payment;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Published to Kafka after a payment commits (D13).
 *
 * {@code eventId} is unique per event and is what consumers deduplicate on;
 * {@code paymentId} ties the event back to the committed payment.
 */
public record PaymentCompletedEvent(
        UUID eventId,
        long paymentId,
        String requestId,
        long fromAccountId,
        long toAccountId,
        long amount,
        OffsetDateTime completedAt) {

    static PaymentCompletedEvent from(Payment payment) {
        return new PaymentCompletedEvent(
                UUID.randomUUID(),
                payment.id(),
                payment.requestId(),
                payment.fromAccountId(),
                payment.toAccountId(),
                payment.amount(),
                payment.createdAt());
    }
}
