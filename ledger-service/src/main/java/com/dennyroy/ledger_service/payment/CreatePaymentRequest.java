package com.dennyroy.ledger_service.payment;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /payments}. {@code amount} is in cents.
 *
 * {@code requestId} is the idempotency key (Step 19, D16): required, and
 * unique per client (the OAuth2 client in the access token, Step 24). Sending the same
 * request id again returns the first request's result without moving money.
 */
public record CreatePaymentRequest(
        @NotBlank @Size(max = 100) String requestId,
        @NotNull Long fromAccountId,
        @NotNull Long toAccountId,
        @NotNull @Positive Long amount) {
}
