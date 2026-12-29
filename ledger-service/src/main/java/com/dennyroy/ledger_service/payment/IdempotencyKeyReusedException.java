package com.dennyroy.ledger_service.payment;

/**
 * The request id was already used by this client for a different payment
 * (different accounts or amount). Mapped to HTTP 422. Returning the old
 * result would tell the client a payment it never asked for had succeeded.
 */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String requestId) {
        super("Request id '" + requestId + "' was already used for a different payment");
    }
}
