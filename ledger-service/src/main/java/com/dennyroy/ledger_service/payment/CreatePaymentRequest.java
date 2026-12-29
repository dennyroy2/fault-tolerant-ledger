package com.dennyroy.ledger_service.payment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /payments}. {@code amount} is in cents.
 *
 * {@code requestId} is accepted and stored but, in v1, not required and not
 * unique (D12): a retried request is applied again. Fixed in Step 19.
 */
public record CreatePaymentRequest(
        @Size(max = 100) String requestId,
        @NotNull Long fromAccountId,
        @NotNull Long toAccountId,
        @NotNull @Positive Long amount) {
}
