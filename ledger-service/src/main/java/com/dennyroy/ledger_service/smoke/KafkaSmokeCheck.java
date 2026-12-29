package com.dennyroy.ledger_service.smoke;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Phase 0 smoke check: proves the app can publish to and consume from Kafka.
 *
 * On startup it sends one message to the {@value #TOPIC} topic and logs it; the
 * listener in this same class logs it when it comes back. Temporary scaffolding:
 * remove it once real payment events exist (Step 10).
 */
@Configuration
public class KafkaSmokeCheck {

    public static final String TOPIC = "smoke-test";

    private static final Logger log = LoggerFactory.getLogger(KafkaSmokeCheck.class);

    /** Released once a message arrives, so tests can wait for the round trip. */
    private final CountDownLatch received = new CountDownLatch(1);

    /** Declares the topic; Spring's KafkaAdmin creates it on startup if missing. */
    @Bean
    NewTopic smokeTestTopic() {
        return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
    }

    /** Runs once the application has started and publishes a single message. */
    @Bean
    ApplicationRunner sendSmokeMessage(KafkaTemplate<String, String> kafkaTemplate) {
        return args -> {
            String message = "hello from ledger-service at " + Instant.now();
            // send() is asynchronous; get() blocks until the broker acknowledges,
            // so "sent" in the log really means Kafka accepted it.
            kafkaTemplate.send(TOPIC, message).get(10, TimeUnit.SECONDS);
            log.info("Kafka smoke check: SENT     '{}'", message);
        };
    }

    @KafkaListener(topics = TOPIC)
    void receive(String message) {
        log.info("Kafka smoke check: RECEIVED '{}'", message);
        received.countDown();
    }

    /** True if at least one message was received within the timeout. */
    public boolean awaitReceived(Duration timeout) throws InterruptedException {
        return received.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }
}
