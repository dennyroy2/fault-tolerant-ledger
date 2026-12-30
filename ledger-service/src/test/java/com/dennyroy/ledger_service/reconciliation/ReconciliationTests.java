package com.dennyroy.ledger_service.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Step 29: on healthy data the reconciliation reports zero mismatches,
 * including while payments are committing during the run.
 */
class ReconciliationTests extends IntegrationTestSupport {

    @Autowired
    ReconciliationJob job;

    private void pay(long from, long to, long amount) {
        var response = post("/payments", Map.of("requestId", "rec-" + UUID.randomUUID(),
                "fromAccountId", from, "toAccountId", to, "amount", amount));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void healthyDataHasZeroMismatches() {
        long a = createAccount(10_000);
        long b = createAccount(0);
        for (int i = 0; i < 20; i++) {
            pay(a, b, 100 + i);
        }

        var run = post("/reconciliation/runs", Map.of());

        assertThat(run.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(run.getBody())
                .containsEntry("clean", true)
                .containsEntry("mismatchCount", 0)
                .containsEntry("trigger", "MANUAL")
                .containsEntry("mismatches", List.of());
        assertThat(((Number) run.getBody().get("paymentsChecked")).longValue()).isGreaterThanOrEqualTo(20);
        assertThat(((Number) run.getBody().get("auditEntriesChecked")).longValue()).isGreaterThanOrEqualTo(22);
    }

    @Test
    void theLatestRunIsRecordedAndReadable() {
        var run = post("/reconciliation/runs", Map.of());
        var latest = get("/reconciliation/runs/latest");

        assertThat(latest.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(latest.getBody().get("runId")).isEqualTo(run.getBody().get("runId"));
        assertThat(latest.getBody()).containsEntry("clean", true);
    }

    @Test
    void paymentsCommittingDuringTheRunAreNotFalseMismatches() throws Exception {
        // Each run reads one snapshot, so a payment is either entirely in it
        // (balances, lines, event, audit entry) or entirely not.
        List<Long> ids = List.of(createAccount(1_000_000), createAccount(1_000_000), createAccount(1_000_000));
        var stop = new AtomicBoolean();
        List<ReconciliationReport> reports = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> payers = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int offset = t;
                payers.add(pool.submit(() -> {
                    for (int i = 0; !stop.get(); i++) {
                        pay(ids.get((i + offset) % 3), ids.get((i + offset + 1) % 3), 1);
                    }
                }));
            }
            try {
                for (int r = 0; r < 10; r++) {
                    reports.add(job.run("MANUAL"));
                }
            } finally {
                stop.set(true);   // always, or a failure above would leave the payers running forever
            }
            for (var f : payers) {
                f.get();
            }
        }

        assertThat(reports).allSatisfy(r -> assertThat(r.mismatches()).isEmpty());
        assertThat(reports.getLast().paymentsChecked()).isGreaterThan(reports.getFirst().paymentsChecked());
        assertThat(job.run("MANUAL").clean()).isTrue();
    }

    @Test
    void runningItNeedsTheAuditScope() {
        var withoutScope = http.post().uri("/reconciliation/runs")
                .header("Authorization", "Bearer " + TestTokens.token("payment-client")
                        .scopes(TestTokens.PAYMENTS_WRITE, TestTokens.ACCOUNTS_READ).encode())
                .retrieve().toEntity(JSON_OBJECT);
        var auditor = getWithToken("/reconciliation/runs/latest",
                TestTokens.token("auditor").scopes(TestTokens.AUDIT_READ).encode());

        assertThat(withoutScope.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(auditor.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.NOT_FOUND);
    }
}
