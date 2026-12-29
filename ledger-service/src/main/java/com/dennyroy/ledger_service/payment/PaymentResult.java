package com.dennyroy.ledger_service.payment;

/**
 * What {@code POST /payments} did. {@code replayed} is true when the result
 * comes from the idempotency key's stored result rather than from running
 * the payment now (Step 19). The client sees an identical response either way,
 * plus an {@code Idempotent-Replayed: true} header on replays.
 */
public record PaymentResult(Payment payment, boolean replayed) {
}
