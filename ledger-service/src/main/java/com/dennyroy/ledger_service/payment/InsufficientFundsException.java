package com.dennyroy.ledger_service.payment;

/** The sender's balance doesn't cover the payment; mapped to HTTP 422. */
public class InsufficientFundsException extends RuntimeException {

    private final boolean replayed;

    public InsufficientFundsException(long accountId, long balance, long amount) {
        this(accountId, balance, amount, false);
    }

    /**
     * @param replayed true when this is the stored result of an earlier
     *                 request with the same idempotency key (Step 19)
     */
    public InsufficientFundsException(long accountId, long balance, long amount, boolean replayed) {
        super("Account " + accountId + " has balance " + balance + " but the payment needs " + amount);
        this.replayed = replayed;
    }

    public boolean replayed() {
        return replayed;
    }
}
