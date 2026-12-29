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

    public long insert(String ownerClient, long balance) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO accounts (owner_client, balance) VALUES (:owner, :balance)")
                .param("owner", ownerClient)
                .param("balance", balance)
                .update(keys, "id");
        return keys.getKeyAs(Long.class);
    }

    /** Plain read with no lock. In v1 the payment code relies on this (deliberately racy). */
    public Optional<Account> findById(long id) {
        return jdbc.sql("SELECT id, owner_client, balance, created_at FROM accounts WHERE id = :id")
                .param("id", id)
                .query(Account.class)
                .optional();
    }

    /**
     * Overwrites the balance with an absolute value computed by the caller.
     * v1 flaw (D12): if two transactions read the same old balance, the second
     * write silently discards the first ("lost update"). Fixed in Step 18.
     */
    public void setBalance(long id, long newBalance) {
        jdbc.sql("UPDATE accounts SET balance = :balance WHERE id = :id")
                .param("balance", newBalance)
                .param("id", id)
                .update();
    }
}
