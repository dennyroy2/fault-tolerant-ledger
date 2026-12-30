package com.dennyroy.ledger_service.payment;

import com.dennyroy.ledger_service.web.Limits;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/**
 * Body of {@code POST /payments}. {@code amount} is in cents.
 *
 * {@code requestId} is the idempotency key (Step 19, D16): required, and
 * unique per client (the OAuth2 client in the access token, Step 24). Sending the same
 * request id again returns the first request's result without moving money.
 *
 * Step 28: every field is validated; a violation is a 400 problem response
 * listing each failing field (D24).
 */
public record CreatePaymentRequest(
        @NotNull
        @Pattern(regexp = Limits.REQUEST_ID_PATTERN,
                message = "must be 1 to 100 printable ASCII characters, with no spaces")
        String requestId,

        @NotNull @Positive Long fromAccountId,

        @NotNull @Positive Long toAccountId,

        @NotNull @Positive
        @Max(value = Limits.MAX_PAYMENT_CENTS, message = "must be at most " + Limits.MAX_PAYMENT_CENTS + " cents")
        Long amount) {
}
