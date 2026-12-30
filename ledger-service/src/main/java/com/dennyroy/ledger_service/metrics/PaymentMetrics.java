package com.dennyroy.ledger_service.metrics;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.limits.SendingLimitExceededException;
import com.dennyroy.ledger_service.payment.IdempotencyKeyReusedException;
import com.dennyroy.ledger_service.payment.InsufficientFundsException;
import com.dennyroy.ledger_service.payment.InvalidPaymentException;
import com.dennyroy.ledger_service.web.NotAccountOwnerException;
import com.dennyroy.ledger_service.web.NotFoundException;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Payment metrics (Step 31, D27).
 *
 * <ul>
 * <li>{@code ledger.payments} (counter), tagged {@code outcome} and
 * {@code reason}: every payment request that reached the payment logic.
 * {@code completed} moved money; {@code replayed} was answered from its
 * idempotency key; {@code rejected} was refused, with the reason;
 * {@code failed} is an unexpected error (a 500).</li>
 * <li>{@code ledger.payment.latency} (timer): how long the payment logic
 * took, whatever the outcome. Publishes p50, p95 and p99 computed in the
 * service over a sliding window of about 30 seconds, so they can be read
 * straight off /actuator/prometheus ({@code quantile="0.99"}) with no
 * Prometheus server. They can't be averaged across instances; for that,
 * {@code http.server.requests} (uri="/payments") has histogram buckets and
 * Prometheus's {@code histogram_quantile} gives any percentile. (Micrometer's
 * Prometheus registry writes a timer with buckets as a histogram only and
 * drops its in-service percentiles, so one timer can't do both.)</li>
 * </ul>
 *
 * Every outcome and reason is registered at start-up, so each series exists
 * (at 0) before the first payment, and a dashboard never shows "no data"
 * for a reason that simply hasn't happened yet.
 *
 * Requests refused before the payment logic (no token, bad JSON, a
 * validation error) aren't counted here; Spring's own
 * {@code http.server.requests} counts those by status.
 */
@Component
public class PaymentMetrics {

    /** Why a payment was refused. The tag value is the lower-case name. */
    public enum Reason {
        INSUFFICIENT_FUNDS, DAILY_LIMIT, VELOCITY_LIMIT, NOT_ACCOUNT_OWNER, ACCOUNT_NOT_FOUND,
        IDEMPOTENCY_KEY_REUSED, INVALID_PAYMENT;

        String tag() {
            return name().toLowerCase();
        }
    }

    public static final String PAYMENTS = "ledger.payments";
    public static final String LATENCY = "ledger.payment.latency";

    private final Counter completed;
    private final Counter replayed;
    private final Counter failed;
    private final Map<Reason, Counter> rejected = new EnumMap<>(Reason.class);
    private final Timer latency;

    public PaymentMetrics(MeterRegistry registry) {
        completed = counter(registry, "completed", "none");
        replayed = counter(registry, "replayed", "none");
        failed = counter(registry, "failed", "error");
        for (Reason reason : Reason.values()) {
            rejected.put(reason, counter(registry, "rejected", reason.tag()));
        }
        latency = Timer.builder(LATENCY)
                .description("Time spent in the payment logic, any outcome")
                .publishPercentiles(0.5, 0.95, 0.99)
                // The in-service percentiles cover roughly the last 30 s
                // (3 buffers rotating every 10 s), so they move with the load.
                .distributionStatisticExpiry(Duration.ofSeconds(30))
                .distributionStatisticBufferLength(3)
                .register(registry);
    }

    private static Counter counter(MeterRegistry registry, String outcome, String reason) {
        return Counter.builder(PAYMENTS)
                .description("Payment requests by outcome")
                .tag("outcome", outcome)
                .tag("reason", reason)
                .register(registry);
    }

    /** Starts timing one payment request. */
    public Timer.Sample start() {
        return Timer.start();
    }

    public void completed(Timer.Sample sample, boolean wasReplay) {
        sample.stop(latency);
        (wasReplay ? replayed : completed).increment();
    }

    /** Records a payment that ended in {@code error}: a known refusal, or a failure. */
    public void ended(Timer.Sample sample, Throwable error) {
        sample.stop(latency);
        Reason reason = reasonFor(error);
        (reason == null ? failed : rejected.get(reason)).increment();
    }

    /** The refusal reason for an exception from the payment logic; null if it's not a refusal. */
    static Reason reasonFor(Throwable error) {
        return switch (error) {
            case InsufficientFundsException e -> Reason.INSUFFICIENT_FUNDS;
            case SendingLimitExceededException e -> e.kind() == SendingLimitExceededException.Kind.DAILY
                    ? Reason.DAILY_LIMIT : Reason.VELOCITY_LIMIT;
            case NotAccountOwnerException e -> Reason.NOT_ACCOUNT_OWNER;
            case NotFoundException e -> Reason.ACCOUNT_NOT_FOUND;
            case IdempotencyKeyReusedException e -> Reason.IDEMPOTENCY_KEY_REUSED;
            case InvalidPaymentException e -> Reason.INVALID_PAYMENT;
            default -> null;
        };
    }
}
