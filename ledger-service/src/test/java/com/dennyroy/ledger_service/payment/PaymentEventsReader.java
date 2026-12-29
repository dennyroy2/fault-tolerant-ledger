package com.dennyroy.ledger_service.payment;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Test helper: reads the payment-completed topic from the beginning with a
 * fresh consumer group and returns the events for one payment.
 */
@Component
public class PaymentEventsReader {

    private final ConsumerFactory<?, ?> consumerFactory;
    private final JsonMapper json;

    PaymentEventsReader(ConsumerFactory<?, ?> consumerFactory, JsonMapper json) {
        this.consumerFactory = consumerFactory;
        this.json = json;
    }

    /**
     * Polls until at least one event for the payment arrives (or the timeout
     * passes), then keeps polling briefly so duplicates would also be seen.
     */
    public List<PaymentCompletedEvent> eventsFor(long paymentId, Duration timeout) {
        List<PaymentCompletedEvent> found = new ArrayList<>();
        try (Consumer<?, ?> consumer = consumerFactory.createConsumer("test-reader-" + UUID.randomUUID(), null)) {
            consumer.subscribe(List.of(PaymentEvents.TOPIC));
            Instant deadline = Instant.now().plus(timeout);
            Instant settleUntil = null;
            while (Instant.now().isBefore(settleUntil != null ? settleUntil : deadline)) {
                for (ConsumerRecord<?, ?> record : consumer.poll(Duration.ofMillis(250))) {
                    var event = json.readValue((String) record.value(), PaymentCompletedEvent.class);
                    if (event.paymentId() == paymentId) {
                        found.add(event);
                    }
                }
                if (!found.isEmpty() && settleUntil == null) {
                    settleUntil = Instant.now().plusSeconds(1);
                }
            }
        }
        return found;
    }

    /**
     * Counts events per payment for the given payment IDs. Polls until every
     * ID has at least one event (or the timeout passes), then settles for one
     * more second so duplicates would show up as counts above 1.
     */
    public Map<Long, Integer> countsFor(Set<Long> paymentIds, Duration timeout) {
        Map<Long, Integer> counts = new HashMap<>();
        try (Consumer<?, ?> consumer = consumerFactory.createConsumer("test-reader-" + UUID.randomUUID(), null)) {
            consumer.subscribe(List.of(PaymentEvents.TOPIC));
            Instant deadline = Instant.now().plus(timeout);
            Instant settleUntil = null;
            while (Instant.now().isBefore(settleUntil != null ? settleUntil : deadline)) {
                for (ConsumerRecord<?, ?> record : consumer.poll(Duration.ofMillis(250))) {
                    var event = json.readValue((String) record.value(), PaymentCompletedEvent.class);
                    if (paymentIds.contains(event.paymentId())) {
                        counts.merge(event.paymentId(), 1, Integer::sum);
                    }
                }
                if (settleUntil == null && counts.keySet().containsAll(paymentIds)) {
                    settleUntil = Instant.now().plusSeconds(1);
                }
            }
        }
        return counts;
    }
}
