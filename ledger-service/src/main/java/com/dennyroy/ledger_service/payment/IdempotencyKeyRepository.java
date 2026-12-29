package com.dennyroy.ledger_service.payment;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Plain SQL access to {@code idempotency_keys} (Step 19, D16). */
@Repository
public class IdempotencyKeyRepository {

    /** A committed key and the result stored for it. */
    public record StoredKey(
            String clientId,
            String requestId,
            long fromAccountId,
            long toAccountId,
            long amount,
            String outcome,
            Long paymentId,
            Long availableBalance) {

        boolean sameRequestAs(CreatePaymentRequest r) {
            return fromAccountId == r.fromAccountId() && toAccountId == r.toAccountId() && amount == r.amount();
        }
    }

    private final JdbcClient jdbc;

    public IdempotencyKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Tries to claim the key for this request. Returns true if this
     * transaction now owns it, false if it was already committed by an
     * earlier request.
     *
     * If another transaction has inserted the same key but not committed yet,
     * PostgreSQL makes this INSERT wait until that transaction finishes. If it
     * commits, this returns false (conflict). If it rolls back, this insert
     * goes through and returns true. Either way, two identical requests can't
     * both own the key.
     */
    public boolean claim(String clientId, CreatePaymentRequest r) {
        int inserted = jdbc.sql("""
                INSERT INTO idempotency_keys (client_id, request_id, from_account_id, to_account_id, amount)
                VALUES (:client, :request, :from, :to, :amount)
                ON CONFLICT (client_id, request_id) DO NOTHING
                """)
                .param("client", clientId)
                .param("request", r.requestId())
                .param("from", r.fromAccountId())
                .param("to", r.toAccountId())
                .param("amount", r.amount())
                .update();
        return inserted == 1;
    }

    public Optional<StoredKey> find(String clientId, String requestId) {
        return jdbc.sql("""
                SELECT client_id, request_id, from_account_id, to_account_id, amount,
                       outcome, payment_id, available_balance
                FROM idempotency_keys WHERE client_id = :client AND request_id = :request
                """)
                .param("client", clientId)
                .param("request", requestId)
                .query(StoredKey.class)
                .optional();
    }

    public void recordCompleted(String clientId, String requestId, long paymentId) {
        jdbc.sql("""
                UPDATE idempotency_keys SET outcome = 'COMPLETED', payment_id = :payment
                WHERE client_id = :client AND request_id = :request
                """)
                .param("payment", paymentId)
                .param("client", clientId)
                .param("request", requestId)
                .update();
    }

    public void recordInsufficientFunds(String clientId, String requestId, long availableBalance) {
        jdbc.sql("""
                UPDATE idempotency_keys SET outcome = 'INSUFFICIENT_FUNDS', available_balance = :balance
                WHERE client_id = :client AND request_id = :request
                """)
                .param("balance", availableBalance)
                .param("client", clientId)
                .param("request", requestId)
                .update();
    }
}
