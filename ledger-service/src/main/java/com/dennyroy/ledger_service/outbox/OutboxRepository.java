package com.dennyroy.ledger_service.outbox;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Plain SQL access to {@code outbox} (Step 20, D17). */
@Repository
public class OutboxRepository {

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Adds a message to send. Must be called inside the transaction that makes
     * the change the message describes, so both commit or neither does.
     */
    public void add(UUID eventId, String topic, String key, String payload, long paymentId) {
        jdbc.sql("""
                INSERT INTO outbox (event_id, topic, message_key, payload, payment_id)
                VALUES (:eventId, :topic, :key, :payload, :paymentId)
                """)
                .param("eventId", eventId)
                .param("topic", topic)
                .param("key", key)
                .param("payload", payload)
                .param("paymentId", paymentId)
                .update();
    }

    /**
     * The oldest unpublished messages, row-locked until the caller's
     * transaction ends. {@code SKIP LOCKED} lets several relays (more than one
     * service instance) run at once: each takes rows the others haven't
     * locked, so a message isn't sent twice just because two relays saw it.
     */
    public List<OutboxMessage> lockUnpublished(int limit) {
        return jdbc.sql("""
                SELECT id, topic, message_key, payload FROM outbox
                WHERE published_at IS NULL
                ORDER BY id
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
                """)
                .param("limit", limit)
                .query(OutboxMessage.class)
                .list();
    }

    public void markPublished(List<Long> ids) {
        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)")
                .param("ids", ids)
                .update();
    }
}
