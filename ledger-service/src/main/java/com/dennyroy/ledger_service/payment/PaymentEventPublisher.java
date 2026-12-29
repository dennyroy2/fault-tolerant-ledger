package com.dennyroy.ledger_service.payment;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;

import tools.jackson.databind.json.JsonMapper;

/** Publishes {@link PaymentCompletedEvent}s to the {@value #TOPIC} topic. */
@Configuration
public class PaymentEventPublisher {

    public static final String TOPIC = "payment-completed";

    private static final Logger log = LoggerFactory.getLogger(PaymentEventPublisher.class);

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;

    public PaymentEventPublisher(KafkaTemplate<String, String> kafka, JsonMapper json) {
        this.kafka = kafka;
        this.json = json;
    }

    /** Declares the topic; Spring's KafkaAdmin creates it on startup if missing. */
    @Bean
    NewTopic paymentCompletedTopic() {
        return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
    }

    /**
     * Sends the event, keyed by payment ID so a payment's events stay ordered.
     *
     * v1 flaw (D12): fire-and-forget. This returns before Kafka has the
     * message, and it's called *after* the database commit. If the process dies
     * between the commit and the broker's ack, the payment exists but its event
     * never will (invariant 6). The failure callback only logs. Fixed by the
     * transactional outbox in Step 20.
     */
    public void publish(PaymentCompletedEvent event) {
        String key = Long.toString(event.paymentId());
        kafka.send(TOPIC, key, json.writeValueAsString(event))
                .whenComplete((result, error) -> {
                    if (error != null) {
                        log.error("Failed to publish PaymentCompleted for payment {}", event.paymentId(), error);
                    }
                });
    }
}
