package com.dennyroy.ledger_service.limits;

/** An account asked for a limit above the service's (Step 30); mapped to HTTP 400. */
public class LimitAboveServiceLimitException extends RuntimeException {

    private final String field;

    public LimitAboveServiceLimitException(String field, long serviceLimit) {
        super("'" + field + "' can only lower the service limit, which is " + serviceLimit);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
