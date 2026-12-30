package com.dennyroy.ledger_service.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The result of one reconciliation run (Step 29). {@code mismatchCount} is
 * every mismatch found; {@code mismatches} holds at most
 * {@link Reconciler#MAX_PER_CHECK} per check.
 */
public record ReconciliationReport(
        Long runId,
        String trigger,
        Instant startedAt,
        Instant finishedAt,
        boolean clean,
        long accountsChecked,
        long paymentsChecked,
        long eventsChecked,
        long auditEntriesChecked,
        long mismatchCount,
        Map<Mismatch.Check, Long> mismatchesByCheck,
        List<Mismatch> mismatches) {
}
