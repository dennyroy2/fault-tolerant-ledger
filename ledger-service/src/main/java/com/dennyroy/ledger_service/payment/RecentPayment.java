package com.dennyroy.ledger_service.payment;

import java.time.OffsetDateTime;

/**
 * Step 34: a payment as the operator dashboard sees it. Leaves out the
 * caller's requestId (its idempotency key) and anything about the accounts
 * beyond their ids; account numbers are never decrypted for this view.
 */
public record RecentPayment(
        long id,
        long fromAccountId,
        long toAccountId,
        long amount,
        String status,
        OffsetDateTime createdAt) {
}
