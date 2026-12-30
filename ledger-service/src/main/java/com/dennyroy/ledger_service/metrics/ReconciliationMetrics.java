package com.dennyroy.ledger_service.metrics;

import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * {@code ledger.reconciliation.mismatches} (gauge): the mismatch count of
 * the latest reconciliation run in this process (Step 29, 31). NaN until the
 * first run. Anything above 0 should page someone.
 */
@Component
public class ReconciliationMetrics {

    private final AtomicReference<Double> lastMismatches = new AtomicReference<>(Double.NaN);

    public ReconciliationMetrics(MeterRegistry registry) {
        Gauge.builder("ledger.reconciliation.mismatches", lastMismatches, AtomicReference::get)
                .description("Mismatches found by the latest reconciliation run")
                .register(registry);
    }

    public void lastRun(long mismatches) {
        lastMismatches.set((double) mismatches);
    }
}
