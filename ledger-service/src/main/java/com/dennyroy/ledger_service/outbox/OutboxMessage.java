package com.dennyroy.ledger_service.outbox;

/** An unpublished row of the {@code outbox} table, ready to send to Kafka. */
public record OutboxMessage(long id, String topic, String messageKey, String payload) {
}
