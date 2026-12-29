package com.dennyroy.ledger_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proves the invariant checker isn't vacuous: deliberately corrupt data and
 * check it's reported. Each test runs in a transaction that is rolled back,
 * so the corruption never leaks into other tests.
 */
@Transactional
class LedgerInvariantsTests extends IntegrationTestSupport {

    @Autowired
    LedgerInvariants invariants;

    @Autowired
    JdbcClient jdbc;

    private long insertAccountWithOpeningBalance(long balance) {
        long id = jdbc.sql("INSERT INTO accounts (owner_client, balance) VALUES ('t', :b) RETURNING id")
                .param("b", balance).query(Long.class).single();
        jdbc.sql("INSERT INTO ledger_entries (account_id, kind, amount) VALUES (:a, 'OPENING_BALANCE', :b)")
                .param("a", id).param("b", balance).update();
        return id;
    }

    @Test
    void reportsBalanceEditedOutsideTheLedger() {
        long id = insertAccountWithOpeningBalance(1_000);
        jdbc.sql("UPDATE accounts SET balance = 1_050 WHERE id = :id").param("id", id).update();

        assertThat(invariants.violations())
                .anySatisfy(v -> assertThat(v).startsWith("Invariant 1").contains("diff +50"))
                .anySatisfy(v -> assertThat(v).startsWith("Invariant 4").contains("account " + id));
    }

    @Test
    void reportsPaymentWithAMissingLedgerLine() {
        long a = insertAccountWithOpeningBalance(1_000);
        long b = insertAccountWithOpeningBalance(0);
        long p = jdbc.sql("""
                INSERT INTO payments (from_account_id, to_account_id, amount, status)
                VALUES (:a, :b, 100, 'COMPLETED') RETURNING id
                """).param("a", a).param("b", b).query(Long.class).single();
        jdbc.sql("INSERT INTO ledger_entries (account_id, payment_id, kind, amount) VALUES (:a, :p, 'PAYMENT', -100)")
                .param("a", a).param("p", p).update();

        assertThat(invariants.violations())
                .anySatisfy(v -> assertThat(v).startsWith("Invariant 3").contains("payment " + p));
    }

    @Test
    void reportsOverdraft() {
        long id = insertAccountWithOpeningBalance(0);
        // V3's CHECK (balance >= 0) would refuse this corruption, so drop it
        // first. DDL is transactional in PostgreSQL: the rollback restores it.
        jdbc.sql("ALTER TABLE accounts DROP CONSTRAINT accounts_balance_non_negative").update();
        jdbc.sql("UPDATE accounts SET balance = -1 WHERE id = :id").param("id", id).update();

        assertThat(invariants.violations())
                .anySatisfy(v -> assertThat(v).startsWith("Invariant 5").contains("account " + id));
    }

    @Test
    void databaseRejectsANegativeBalance() {
        long id = insertAccountWithOpeningBalance(0);

        assertThatThrownBy(() -> jdbc.sql("UPDATE accounts SET balance = -1 WHERE id = :id").param("id", id).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("accounts_balance_non_negative");
    }
}
