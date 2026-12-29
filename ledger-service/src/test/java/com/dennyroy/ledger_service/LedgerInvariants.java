package com.dennyroy.ledger_service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Checks the database-level invariants from LEDGER-ROADMAP.md across the whole
 * ledger and returns a human-readable line per violation (empty = all hold).
 *
 * A small Java preview of the harness's invariant checker (Step 13), which
 * will run the same checks from outside the service.
 */
@Component
public class LedgerInvariants {

    private final JdbcClient jdbc;

    public LedgerInvariants(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<String> violations() {
        List<String> violations = new ArrayList<>();

        // 1. Conservation: payments only move money, so the total of all
        //    balances must equal the total of all opening balances.
        long totalBalance = jdbc.sql("SELECT coalesce(sum(balance), 0) FROM accounts")
                .query(Long.class).single();
        long totalOpening = jdbc.sql("SELECT coalesce(sum(amount), 0) FROM ledger_entries WHERE kind = 'OPENING_BALANCE'")
                .query(Long.class).single();
        if (totalBalance != totalOpening) {
            violations.add("Invariant 1 (conservation): total balance %d != total opening balances %d (diff %+d)"
                    .formatted(totalBalance, totalOpening, totalBalance - totalOpening));
        }

        // 3. Balanced entries: every payment has exactly two lines summing to zero.
        jdbc.sql("""
                SELECT p.id, count(e.id), coalesce(sum(e.amount), 0)
                FROM payments p LEFT JOIN ledger_entries e ON e.payment_id = p.id
                GROUP BY p.id
                HAVING count(e.id) <> 2 OR coalesce(sum(e.amount), 0) <> 0
                """)
                .query((rs, n) -> "Invariant 3 (balanced entries): payment %d has %d lines summing to %d"
                        .formatted(rs.getLong(1), rs.getLong(2), rs.getLong(3)))
                .list()
                .forEach(violations::add);

        // 4. Balances match history: stored balance = sum of the account's lines.
        jdbc.sql("""
                SELECT a.id, a.balance, coalesce(sum(e.amount), 0)
                FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
                GROUP BY a.id, a.balance
                HAVING a.balance <> coalesce(sum(e.amount), 0)
                """)
                .query((rs, n) -> "Invariant 4 (balance matches history): account %d balance %d but lines sum to %d"
                        .formatted(rs.getLong(1), rs.getLong(2), rs.getLong(3)))
                .list()
                .forEach(violations::add);

        // 5. No overdrafts.
        jdbc.sql("SELECT id, balance FROM accounts WHERE balance < 0")
                .query((rs, n) -> "Invariant 5 (no overdraft): account %d balance %d"
                        .formatted(rs.getLong(1), rs.getLong(2)))
                .list()
                .forEach(violations::add);

        return violations;
    }
}
