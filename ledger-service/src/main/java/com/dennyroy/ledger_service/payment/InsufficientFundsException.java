package com.dennyroy.ledger_service.payment;

/** The sender's balance doesn't cover the payment; mapped to HTTP 422. */
public class InsufficientFundsException extends RuntimeException {

    public InsufficientFundsException(long accountId, long balance, long amount) {
        super("Account " + accountId + " has balance " + balance + " but the payment needs " + amount);
    }
}
