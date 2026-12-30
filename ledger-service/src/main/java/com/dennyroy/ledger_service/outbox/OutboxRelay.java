package com.dennyroy.ledger_service.outbox;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.metrics.OutboxMetrics;

/**
 * Moves committed outbox rows to Kafka (Step 20, D17).
 *
 * Every {@code ledger.outbox.poll-interval-ms} it takes a batch of unpublished
 * rows (row-locked), sends them, waits until Kafka has acknowledged every one,
 * then marks them published, all in one database transaction:
 *
 * <ul>
 *   <li>Kafka down or slow: the wait fails, the transaction rolls back, and
 *       the rows stay unpublished for the next attempt. Nothing is lost.</li>
 *   <li>Crash before Kafka acknowledges: same as above, sent after restart.</li>
 *   <li>Crash after Kafka acknowledges, before the commit: the rows are sent
 *       again after restart. So delivery is at-least-once, and duplicates
 *       carry the same eventId. Step 21 makes the consumer skip them.</li>
 * </ul>
 *
 * It runs inside the ledger service, so it dies and restarts with it, and
 * the crash harness kills it too.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final int batchSize;
    private final long sendTimeoutMs;
    private final OutboxMetrics metrics;

    public OutboxRelay(
            OutboxRepository outbox,
            KafkaTemplate<String, String> kafka,
            TransactionTemplate tx,
            @Value("${ledger.outbox.batch-size:500}") int batchSize,
            @Value("${ledger.outbox.send-timeout-ms:10000}") long sendTimeoutMs,
            OutboxMetrics metrics) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.tx = tx;
        this.batchSize = batchSize;
        this.sendTimeoutMs = sendTimeoutMs;
        this.metrics = metrics;
    }

    /** Drains the outbox: keeps going while batches come back full. */
    @Scheduled(fixedDelayString = "${ledger.outbox.poll-interval-ms:50}")
    public void relay() {
        try {
            while (publishBatch() == batchSize) {
                // a full batch means there may be more waiting
            }
        } catch (RuntimeException e) {
            // Rolled back; the rows are still unpublished and the next tick retries.
            metrics.relayFailed();
            log.warn("Outbox relay failed, will retry: {}", e.toString());
        }
    }

    /** Publishes one batch and returns how many messages it contained. */
    int publishBatch() {
        Integer published = tx.execute(status -> {
            List<OutboxMessage> batch = outbox.lockUnpublished(batchSize);
            if (batch.isEmpty()) {
                return 0;
            }
            // Send them all, then wait for every acknowledgement. The
            // producer keeps per-partition order, so payment ids stay in order.
            CompletableFuture<?>[] acks = batch.stream()
                    .map(m -> kafka.send(m.topic(), m.messageKey(), m.payload()))
                    .toArray(CompletableFuture[]::new);
            try {
                CompletableFuture.allOf(acks).get(sendTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while publishing outbox batch", e);
            } catch (Exception e) {
                throw new IllegalStateException("Kafka did not acknowledge outbox batch", e);
            }
            outbox.markPublished(batch.stream().map(OutboxMessage::id).toList());
            return batch.size();
        });
        int count = published == null ? 0 : published;
        // Counted after the commit: these are now marked published.
        metrics.published(count);
        return count;
    }
}
