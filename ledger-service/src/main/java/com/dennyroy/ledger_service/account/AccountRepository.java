package com.dennyroy.ledger_service.account;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** Plain SQL access to {@code accounts} (D3: JDBC, no ORM). */
@Repository
public class AccountRepository {

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLUMNS =
            "id, owner_client, balance, created_at, account_number_enc, daily_send_limit, payments_per_minute";

    /** {@code dailySendLimit} and {@code paymentsPerMinute} may be null: the service limit applies (Step 30). */
    public long insert(String ownerClient, long balance, Long dailySendLimit, Integer paymentsPerMinute) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO accounts (owner_client, balance, daily_send_limit, payments_per_minute)
                VALUES (:owner, :balance, :daily, :perMinute)
                """)
                .param("owner", ownerClient)
                .param("balance", balance)
                .param("daily", dailySendLimit, java.sql.Types.BIGINT)
                .param("perMinute", paymentsPerMinute, java.sql.Types.INTEGER)
                .update(keys, "id");
        return keys.getKeyAs(Long.class);
    }

    /**
     * Stores the already-encrypted account number (Step 26). A separate
     * UPDATE because the ciphertext is bound to the row id (D22), which only
     * exists after the INSERT. Both run in the same transaction.
     */
    public void setAccountNumberEnc(long id, byte[] ciphertext) {
        jdbc.sql("UPDATE accounts SET account_number_enc = :enc WHERE id = :id")
                .param("enc", ciphertext)
                .param("id", id)
                .update();
    }

    /** Plain read with no lock. Fine for displaying an account, never for moving money. */
    public Optional<Account> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id")
                .param("id", id)
                .query(Account.class)
                .optional();
    }

    /**
     * Reads the account and takes a row lock on it (Step 18). The lock is held
     * until the surrounding transaction commits or rolls back, so any other
     * transaction that wants to lock or update this row waits here. Must be
     * called inside a transaction.
     */
    public Optional<Account> findByIdForUpdate(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(Account.class)
                .optional();
    }

    /**
     * Adds {@code delta} (negative for a debit) to the balance in the database,
     * relative to whatever value is committed at that moment. Replaces v1's
     * absolute {@code SET balance = :computed}, which could overwrite another
     * transaction's update. The CHECK (balance >= 0) constraint (V3) rejects
     * any update that would overdraw the account.
     */
    public void adjustBalance(long id, long delta) {
        jdbc.sql("UPDATE accounts SET balance = balance + :delta WHERE id = :id")
                .param("delta", delta)
                .param("id", id)
                .update();
    }
}
