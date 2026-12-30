package com.dennyroy.ledger_service.reconciliation;

import java.sql.Timestamp;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.reconciliation.Mismatch.Check;

/** Stores and reads reconciliation runs (Step 29). */
@Repository
public class ReconciliationRepository {

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Saves the run and its mismatches together; returns the run id. */
    @Transactional
    public long save(ReconciliationReport r) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO reconciliation_runs (started_at, finished_at, trigger, status, accounts_checked,
                    payments_checked, events_checked, audit_entries_checked, mismatch_count)
                VALUES (:started, :finished, :trigger, :status, :accounts, :payments, :events, :audit, :mismatches)""")
                .param("started", Timestamp.from(r.startedAt()))
                .param("finished", Timestamp.from(r.finishedAt()))
                .param("trigger", r.trigger())
                .param("status", r.clean() ? "CLEAN" : "MISMATCHES")
                .param("accounts", r.accountsChecked())
                .param("payments", r.paymentsChecked())
                .param("events", r.eventsChecked())
                .param("audit", r.auditEntriesChecked())
                .param("mismatches", r.mismatchCount())
                .update(keys, "id");
        long runId = keys.getKeyAs(Long.class);
        for (Mismatch m : r.mismatches()) {
            jdbc.sql("INSERT INTO reconciliation_mismatches (run_id, check_name, subject, detail) VALUES (:run, :c, :s, :d)")
                    .param("run", runId).param("c", m.check().name()).param("s", m.subject()).param("d", m.detail())
                    .update();
        }
        return runId;
    }

    public Optional<ReconciliationReport> latest() {
        return jdbc.sql("SELECT id FROM reconciliation_runs ORDER BY id DESC LIMIT 1")
                .query(Long.class).optional().flatMap(this::find);
    }

    public Optional<ReconciliationReport> find(long runId) {
        List<Mismatch> mismatches = jdbc.sql(
                        "SELECT check_name, subject, detail FROM reconciliation_mismatches WHERE run_id = :id ORDER BY id")
                .param("id", runId)
                .query((rs, n) -> new Mismatch(Check.valueOf(rs.getString(1)), rs.getString(2), rs.getString(3)))
                .list();
        Map<Check, Long> byCheck = new EnumMap<>(Check.class);
        mismatches.forEach(m -> byCheck.merge(m.check(), 1L, Long::sum));
        return jdbc.sql("SELECT * FROM reconciliation_runs WHERE id = :id")
                .param("id", runId)
                .query((rs, n) -> new ReconciliationReport(
                        rs.getLong("id"),
                        rs.getString("trigger"),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getTimestamp("finished_at").toInstant(),
                        "CLEAN".equals(rs.getString("status")),
                        rs.getLong("accounts_checked"),
                        rs.getLong("payments_checked"),
                        rs.getLong("events_checked"),
                        rs.getLong("audit_entries_checked"),
                        rs.getLong("mismatch_count"),
                        byCheck,   // counts of the stored mismatches (capped per check)
                        mismatches))
                .optional();
    }
}
