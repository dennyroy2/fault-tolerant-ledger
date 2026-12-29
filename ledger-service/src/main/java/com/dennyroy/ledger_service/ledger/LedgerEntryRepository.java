package com.dennyroy.ledger_service.ledger;

import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Plain SQL access to {@code ledger_entries}. Rows are only ever inserted, never updated. */
@Repository
public class LedgerEntryRepository {

    private final JdbcClient jdbc;

    public LedgerEntryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertOpeningBalance(long accountId, long amount) {
        jdbc.sql("""
                INSERT INTO ledger_entries (account_id, payment_id, kind, amount)
                VALUES (:account, NULL, 'OPENING_BALANCE', :amount)
                """)
                .param("account", accountId)
                .param("amount", amount)
                .update();
    }

    /** One side of a payment: negative for the sender, positive for the receiver. */
    public void insertPaymentLine(long accountId, long paymentId, long signedAmount) {
        jdbc.sql("""
                INSERT INTO ledger_entries (account_id, payment_id, kind, amount)
                VALUES (:account, :payment, 'PAYMENT', :amount)
                """)
                .param("account", accountId)
                .param("payment", paymentId)
                .param("amount", signedAmount)
                .update();
    }

    public List<LedgerEntry> findRecentByAccount(long accountId, int limit) {
        return jdbc.sql("""
                SELECT id, account_id, payment_id, kind, amount, created_at
                FROM ledger_entries
                WHERE account_id = :account
                ORDER BY id DESC
                LIMIT :limit
                """)
                .param("account", accountId)
                .param("limit", limit)
                .query(LedgerEntry.class)
                .list();
    }
}
