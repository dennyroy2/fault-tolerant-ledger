package com.dennyroy.ledger_service.payment;

import java.time.OffsetDateTime;

/** A row of the {@code payments} table. Amount is in cents. */
public record Payment(
        long id,
        String requestId,
        long fromAccountId,
        long toAccountId,
        long amount,
        String status,
        OffsetDateTime createdAt) {
}
