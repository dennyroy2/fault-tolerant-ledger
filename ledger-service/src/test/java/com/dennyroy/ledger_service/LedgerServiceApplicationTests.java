package com.dennyroy.ledger_service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.smoke.KafkaSmokeCheck;

/**
 * Phase 0 integration test: the whole app starts against real PostgreSQL and
 * Kafka containers (no mocks), Flyway migrations run, and Kafka round-trips.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerServiceApplicationTests {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    KafkaSmokeCheck kafkaSmokeCheck;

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

    @Test
    void kafkaMessageMakesRoundTrip() throws InterruptedException {
        assertThat(kafkaSmokeCheck.awaitReceived(Duration.ofSeconds(30)))
                .as("smoke-test message should be consumed within 30s")
                .isTrue();
    }
}
