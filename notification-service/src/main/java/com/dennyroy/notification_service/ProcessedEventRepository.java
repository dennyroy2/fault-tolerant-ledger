package com.dennyroy.notification_service;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Event ids this service has already handled (Step 21, D18). */
@Repository
public class ProcessedEventRepository {

    private final JdbcClient jdbc;

    public ProcessedEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the event as processed. Returns true if this is the first time
     * (go ahead and handle it), false if it was already recorded (skip it).
     *
     * If another consumer is handling the same event right now (possible
     * during a partition rebalance), this INSERT waits for that transaction:
     * if it commits, this returns false; if it rolls back, this one wins.
     */
    public boolean markProcessed(UUID eventId) {
        return jdbc.sql("""
                INSERT INTO notification.processed_events (event_id) VALUES (:id)
                ON CONFLICT (event_id) DO NOTHING
                """)
                .param("id", eventId)
                .update() == 1;
    }
}
