package com.dennyroy.notification_service;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * The ledger's PaymentCompleted event (D13), as this service reads it.
 *
 * A deliberate copy, not a shared library (D5): the services only share the
 * JSON contract. Unknown fields are ignored (Jackson 3 default), so the ledger
 * can add fields without breaking this consumer.
 */
public record PaymentCompletedEvent(
        UUID eventId,
        long paymentId,
        String requestId,
        long fromAccountId,
        long toAccountId,
        long amount,
        OffsetDateTime completedAt) {
}
