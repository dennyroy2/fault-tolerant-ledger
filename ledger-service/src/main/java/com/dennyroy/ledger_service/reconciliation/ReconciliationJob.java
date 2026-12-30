package com.dennyroy.ledger_service.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.metrics.ReconciliationMetrics;

/**
 * Runs the reconciliation on a schedule (every 15 minutes by default,
 * {@code ledger.reconciliation.cron}; "-" turns it off) and on demand via
 * {@code POST /reconciliation/runs}, and records every run (Step 29, D25).
 *
 * A clean run logs at INFO; mismatches log at ERROR with a count per check,
 * so they can be alerted on. The job only reports; it never repairs data.
 */
@Component
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final Reconciler reconciler;
    private final ReconciliationRepository runs;
    private final ReconciliationMetrics metrics;

    public ReconciliationJob(Reconciler reconciler, ReconciliationRepository runs, ReconciliationMetrics metrics) {
        this.reconciler = reconciler;
        this.runs = runs;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${ledger.reconciliation.cron:0 */15 * * * *}")
    void scheduled() {
        run("SCHEDULED");
    }

    public ReconciliationReport run(String trigger) {
        ReconciliationReport report = reconciler.check(trigger);
        long id = runs.save(report);
        metrics.lastRun(report.mismatchCount());
        if (report.clean()) {
            log.info("Reconciliation run {} ({}): clean. {} accounts, {} payments, {} events, {} audit entries",
                    id, trigger, report.accountsChecked(), report.paymentsChecked(), report.eventsChecked(),
                    report.auditEntriesChecked());
        } else {
            log.error("Reconciliation run {} ({}): {} MISMATCHES {}", id, trigger, report.mismatchCount(),
                    report.mismatchesByCheck());
        }
        return runs.find(id).orElseThrow();
    }
}
