package com.dennyroy.ledger_service.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Outbox metrics (Step 31, D27).
 *
 * <ul>
 * <li>{@code ledger.outbox.backlog} (gauge): events committed but not yet
 * acknowledged by Kafka. Near 0 when healthy; it grows while Kafka is down
 * or the relay is stuck, and drains when they recover.</li>
 * <li>{@code ledger.outbox.oldest.age} (gauge, seconds): how long the oldest
 * of those has waited. 0 when the backlog is empty. A backlog can be large
 * but young under a burst; an old one means nothing is moving.</li>
 * <li>{@code ledger.outbox.published} and
 * {@code ledger.outbox.relay.failures} (counters): events the relay
 * published, and batches it failed to publish (and will retry).</li>
 * </ul>
 *
 * The gauges are read from the database each time they're scraped, using
 * the partial index on unpublished rows (V5), so they're the truth rather
 * than a counter in memory that a restart would reset. If the database
 * can't be reached they report NaN, which a scraper shows as a gap.
 */
@Component
public class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final JdbcClient jdbc;
    private final Counter published;
    private final Counter relayFailures;

    public OutboxMetrics(MeterRegistry registry, JdbcClient jdbc) {
        this.jdbc = jdbc;
        Gauge.builder("ledger.outbox.backlog", this, OutboxMetrics::backlog)
                .description("Outbox events not yet acknowledged by Kafka")
                .baseUnit("events")
                .register(registry);
        Gauge.builder("ledger.outbox.oldest.age", this, OutboxMetrics::oldestAgeSeconds)
                .description("Seconds the oldest unpublished outbox event has waited")
                .baseUnit("seconds")
                .register(registry);
        published = Counter.builder("ledger.outbox.published")
                .description("Outbox events published to Kafka")
                .baseUnit("events")
                .register(registry);
        relayFailures = Counter.builder("ledger.outbox.relay.failures")
                .description("Outbox batches that failed to publish and will be retried")
                .register(registry);
    }

    double backlog() {
        return query("SELECT count(*) FROM outbox WHERE published_at IS NULL");
    }

    double oldestAgeSeconds() {
        return query("""
                SELECT coalesce(extract(epoch FROM clock_timestamp() - min(created_at)), 0)
                FROM outbox WHERE published_at IS NULL
                """);
    }

    private double query(String sql) {
        try {
            return jdbc.sql(sql).query(Double.class).single();
        } catch (RuntimeException e) {
            log.debug("Outbox gauge unavailable: {}", e.toString());
            return Double.NaN;
        }
    }

    public void published(int events) {
        published.increment(events);
    }

    public void relayFailed() {
        relayFailures.increment();
    }
}
