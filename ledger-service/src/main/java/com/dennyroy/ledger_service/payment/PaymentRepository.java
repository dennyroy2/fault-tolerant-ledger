package com.dennyroy.ledger_service.payment;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a COMPLETED payment and returns the stored row. */
    public Payment insertCompleted(String requestId, long fromAccountId, long toAccountId, long amount) {
        return jdbc.sql("""
                INSERT INTO payments (request_id, from_account_id, to_account_id, amount, status)
                VALUES (:requestId, :from, :to, :amount, 'COMPLETED')
                RETURNING id, request_id, from_account_id, to_account_id, amount, status, created_at
                """)
                .param("requestId", requestId)
                .param("from", fromAccountId)
                .param("to", toAccountId)
                .param("amount", amount)
                .query(Payment.class)
                .single();
    }

    public Optional<Payment> findById(long id) {
        return jdbc.sql("""
                SELECT id, request_id, from_account_id, to_account_id, amount, status, created_at
                FROM payments WHERE id = :id
                """)
                .param("id", id)
                .query(Payment.class)
                .optional();
    }
}
