package com.dennyroy.ledger_service.reconciliation;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dennyroy.ledger_service.web.NotFoundException;

/**
 * Step 29. Both need the {@code audit:read} scope: reconciliation reads
 * everything and changes no money, so it belongs with the auditor.
 * <pre>
 *   POST /reconciliation/runs          run it now; returns the report
 *   GET  /reconciliation/runs/latest   the most recent run (scheduled or manual)
 * </pre>
 */
@RestController
public class ReconciliationController {

    private final ReconciliationJob job;
    private final ReconciliationRepository runs;

    public ReconciliationController(ReconciliationJob job, ReconciliationRepository runs) {
        this.job = job;
        this.runs = runs;
    }

    @PostMapping("/reconciliation/runs")
    ReconciliationReport runNow() {
        return job.run("MANUAL");
    }

    @GetMapping("/reconciliation/runs/latest")
    ReconciliationReport latest() {
        return runs.latest().orElseThrow(() -> new NotFoundException("No reconciliation has run yet"));
    }
}
