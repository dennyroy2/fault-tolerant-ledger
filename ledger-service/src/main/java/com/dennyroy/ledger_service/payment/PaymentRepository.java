package com.dennyroy.ledger_service.payment;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.dennyroy.ledger_service.limits.SendingWindow;

@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a COMPLETED payment and returns the stored row.
     * {@code createdAt} is the moment its sending limits were checked
     * ({@link SendingWindow#at()}), so the limits count it at exactly the
     * time they allowed it (Step 30).
     */
    public Payment insertCompleted(String requestId, long fromAccountId, long toAccountId, long amount,
            OffsetDateTime createdAt) {
        return jdbc.sql("""
                INSERT INTO payments (request_id, from_account_id, to_account_id, amount, status, created_at)
                VALUES (:requestId, :from, :to, :amount, 'COMPLETED', :createdAt)
                RETURNING id, request_id, from_account_id, to_account_id, amount, status, created_at
                """)
                .param("requestId", requestId)
                .param("from", fromAccountId)
                .param("to", toAccountId)
                .param("amount", amount)
                .param("createdAt", createdAt)
                .query(Payment.class)
                .single();
    }

    /**
     * What {@code accountId} has sent in the last 24 hours and the last
     * minute (Step 30). Must be called with the account's row lock held:
     * then every earlier payment from it has committed, and none can commit
     * until this transaction ends, so the counts can't change under us.
     *
     * The reference time is {@code clock_timestamp()} (the real time now,
     * after the lock was granted), not {@code now()} (when the transaction
     * started, possibly before a long wait for the lock). Read once in the
     * CTE so every comparison uses the same instant.
     */
    public SendingWindow sendingWindow(long accountId) {
        return jdbc.sql("""
                WITH t AS (SELECT clock_timestamp() AS at)
                SELECT t.at,
                       coalesce(sum(p.amount), 0)::bigint AS sent_last_day,
                       count(p.id) FILTER (WHERE p.created_at > t.at - interval '1 minute') AS payments_last_minute,
                       min(p.created_at) FILTER (WHERE p.created_at > t.at - interval '1 minute') AS oldest_in_last_minute
                FROM t
                LEFT JOIN payments p
                       ON p.from_account_id = :accountId
                      AND p.created_at > t.at - interval '24 hours'
                GROUP BY t.at
                """)
                .param("accountId", accountId)
                .query(SendingWindow.class)
                .single();
    }

    /** Step 34: the newest {@code limit} payments. Ids come from a sequence, so highest id = most recently inserted. */
    public List<RecentPayment> recent(int limit) {
        return jdbc.sql("""
                SELECT id, from_account_id, to_account_id, amount, status, created_at
                FROM payments ORDER BY id DESC LIMIT :limit
                """)
                .param("limit", limit)
                .query(RecentPayment.class)
                .list();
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
