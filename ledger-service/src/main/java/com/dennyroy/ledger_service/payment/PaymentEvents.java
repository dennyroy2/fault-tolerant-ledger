package com.dennyroy.ledger_service.payment;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import com.dennyroy.ledger_service.outbox.OutboxRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@link PaymentCompletedEvent}s on the {@value #TOPIC} topic (D13).
 *
 * Since Step 20 nothing here talks to Kafka directly: {@link #enqueue} writes
 * the event to the outbox inside the payment's transaction, and
 * {@link com.dennyroy.ledger_service.outbox.OutboxRelay} publishes it.
 */
@Configuration
public class PaymentEvents {

    public static final String TOPIC = "payment-completed";

    private final OutboxRepository outbox;
    private final JsonMapper json;

    public PaymentEvents(OutboxRepository outbox, JsonMapper json) {
        this.outbox = outbox;
        this.json = json;
    }

    /** Declares the topic; Spring's KafkaAdmin creates it on startup if missing. */
    @Bean
    NewTopic paymentCompletedTopic() {
        return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
    }

    /**
     * Adds the event to the outbox. Must be called inside the payment's
     * transaction, so a committed payment always has its event and a
     * rolled-back one never does. Keyed by payment ID, so a payment's events
     * stay on one partition, in order.
     */
    public void enqueue(PaymentCompletedEvent event) {
        outbox.add(event.eventId(), TOPIC, Long.toString(event.paymentId()),
                json.writeValueAsString(event), event.paymentId());
    }
}
