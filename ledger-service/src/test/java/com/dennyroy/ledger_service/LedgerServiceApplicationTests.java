package com.dennyroy.ledger_service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Smoke tests: the whole app starts against real PostgreSQL and Kafka
 * containers (no mocks) and Flyway migrations run.
 */
class LedgerServiceApplicationTests extends IntegrationTestSupport {

    @Autowired
    JdbcClient jdbc;

    @Test
    void contextLoads() {
        // Passing means every bean was created: DataSource, Flyway, Kafka, web layer.
    }

    @Test
    void flywayMigrationsWereApplied() {
        Integer applied = jdbc.sql("SELECT count(*) FROM flyway_schema_history WHERE success")
                .query(Integer.class)
                .single();

        assertThat(applied).isGreaterThanOrEqualTo(2);
    }

    @Test
    void ledgerTablesExist() {
        var tables = jdbc.sql("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = 'public'
                        """)
                .query(String.class)
                .list();

        assertThat(tables).contains("accounts", "payments", "ledger_entries");
    }
}
