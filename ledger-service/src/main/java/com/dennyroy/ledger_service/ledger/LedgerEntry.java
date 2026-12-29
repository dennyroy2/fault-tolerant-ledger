package com.dennyroy.ledger_service.ledger;

import java.time.OffsetDateTime;

/**
 * A row of {@code ledger_entries}: one signed movement on one account.
 * {@code paymentId} is null for OPENING_BALANCE lines (D11).
 */
public record LedgerEntry(
        long id,
        long accountId,
        Long paymentId,
        String kind,
        long amount,
        OffsetDateTime createdAt) {
}
