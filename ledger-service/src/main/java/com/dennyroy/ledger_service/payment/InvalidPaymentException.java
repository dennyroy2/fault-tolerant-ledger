package com.dennyroy.ledger_service.payment;

/** A payment request that is well-formed but not allowed; mapped to HTTP 400. */
public class InvalidPaymentException extends RuntimeException {

    public InvalidPaymentException(String message) {
        super(message);
    }
}
