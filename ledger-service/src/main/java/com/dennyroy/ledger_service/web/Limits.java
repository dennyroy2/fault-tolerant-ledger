package com.dennyroy.ledger_service.web;

/**
 * Upper bounds on request values (Step 28, D24). Generous for any real use,
 * and far enough below {@code Long.MAX_VALUE} that no sum of balances the
 * ledger can reach overflows a BIGINT.
 */
public final class Limits {

    /** Largest single payment: $100,000,000.00 in cents. */
    public static final long MAX_PAYMENT_CENTS = 10_000_000_000L;

    /** Largest opening balance: $1,000,000,000.00 in cents. */
    public static final long MAX_OPENING_BALANCE_CENTS = 100_000_000_000L;

    /** Request ids: printable ASCII only (no spaces, control characters or NUL), at most 100. */
    public static final String REQUEST_ID_PATTERN = "[\\x21-\\x7E]{1,100}";

    private Limits() {
    }
}
