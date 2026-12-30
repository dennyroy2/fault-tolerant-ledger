package com.dennyroy.ledger_service.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.reconciliation.Mismatch.Check;

/**
 * Step 29: each kind of mismatch, created by hand, is flagged, and nothing
 * else is. The accounts and payments are made through the API (committed);
 * the corruption and the reconciliation run in the test's transaction,
 * which is rolled back afterwards, so no other test ever sees it.
 */
@Transactional
class ReconciliationMismatchTests extends IntegrationTestSupport {

    @Autowired
    ReconciliationJob job;

    @Autowired
    JdbcClient jdbc;

    long a;
    long b;
    long paymentId;

    @BeforeEach
    void aHealthyPayment() {
        a = createAccount(10_000);
        b = createAccount(0);
        var response = post("/payments", Map.of("requestId", "mm-" + UUID.randomUUID(),
                "fromAccountId", a, "toAccountId", b, "amount", 2_500));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        paymentId = ((Number) response.getBody().get("id")).longValue();
        assertThat(job.run("MANUAL").clean()).as("clean before the corruption").isTrue();
    }

    private ReconciliationReport reconcile() {
        return job.run("MANUAL");
    }

    @Test
    void aBalanceEditedOutsideTheLedgerIsFlagged() {
        jdbc.sql("UPDATE accounts SET balance = balance + 50 WHERE id = :id").param("id", b).update();

        var report = reconcile();

        assertThat(report.clean()).isFalse();
        assertThat(report.mismatches()).containsExactlyInAnyOrder(
                new Mismatch(Check.CONSERVATION, "ledger", report.mismatches().stream()
                        .filter(m -> m.check() == Check.CONSERVATION).findFirst().orElseThrow().detail()),
                new Mismatch(Check.BALANCE_MISMATCH, "account:" + b, "balance 2550, ledger lines sum to 2500"));
        assertThat(report.mismatches()).filteredOn(m -> m.check() == Check.CONSERVATION)
                .singleElement().satisfies(m -> assertThat(m.detail()).endsWith("(+50)"));
    }

    @Test
    void aMissingLedgerLineIsFlagged() {
        jdbc.sql("DELETE FROM ledger_entries WHERE payment_id = :p AND amount > 0").param("p", paymentId).update();

        var report = reconcile();

        assertThat(report.mismatches()).extracting(Mismatch::check, Mismatch::subject).contains(
                org.assertj.core.groups.Tuple.tuple(Check.UNBALANCED_PAYMENT, "payment:" + paymentId),
                org.assertj.core.groups.Tuple.tuple(Check.BALANCE_MISMATCH, "account:" + b));
    }

    @Test
    void aPaymentWithoutItsEventIsFlagged() {
        jdbc.sql("DELETE FROM outbox WHERE payment_id = :p").param("p", paymentId).update();

        assertThat(reconcile().mismatches())
                .containsExactly(new Mismatch(Check.MISSING_EVENT, "payment:" + paymentId, "no outbox event"));
    }

    @Test
    void anEventThatDisagreesWithItsPaymentIsFlagged() {
        jdbc.sql("UPDATE outbox SET payload = replace(payload, '\"amount\":2500', '\"amount\":25') WHERE payment_id = :p")
                .param("p", paymentId).update();

        assertThat(reconcile().mismatches()).singleElement().satisfies(m -> {
            assertThat(m.check()).isEqualTo(Check.EVENT_MISMATCH);
            assertThat(m.subject()).isEqualTo("payment:" + paymentId);
            assertThat(m.detail()).contains("\"amount\":25");
        });
    }

    @Test
    void aSecondEventForOnePaymentIsFlagged() {
        jdbc.sql("""
                INSERT INTO outbox (event_id, topic, message_key, payload, payment_id, published_at)
                SELECT gen_random_uuid(), topic, message_key, payload, payment_id, now() FROM outbox WHERE payment_id = :p""")
                .param("p", paymentId).update();

        assertThat(reconcile().mismatches())
                .containsExactly(new Mismatch(Check.DUPLICATE_EVENT, "payment:" + paymentId, "2 outbox events"));
    }

    @Test
    void anEventStuckUnpublishedPastTheGraceIsFlagged() {
        jdbc.sql("UPDATE outbox SET published_at = NULL, created_at = now() - interval '10 minutes' WHERE payment_id = :p")
                .param("p", paymentId).update();

        assertThat(reconcile().mismatches()).singleElement().satisfies(m -> {
            assertThat(m.check()).isEqualTo(Check.UNPUBLISHED_EVENT);
            assertThat(m.subject()).isEqualTo("payment:" + paymentId);
        });
    }

    /** As table owner: switch off the append-only trigger (Step 27). The rollback switches it back on. */
    private void deleteAuditEntry(String subject) {
        jdbc.sql("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_update_or_delete").update();
        jdbc.sql("DELETE FROM audit_log WHERE subject = :s").param("s", subject).update();
    }

    private long auditSeq(String subject) {
        return jdbc.sql("SELECT seq FROM audit_log WHERE subject = :s").param("s", subject).query(Long.class).single();
    }

    @Test
    void deletingTheNewestAuditEntryIsCaughtHereThoughTheChainCannotSeeIt() {
        // The payment's entry is the head of the chain: nothing after it
        // points at it, so the hash chain alone still verifies (the gap noted
        // in D23). Reconciliation knows the payment exists, so it catches it.
        assertThat(auditSeq("payment:" + paymentId))
                .isEqualTo(jdbc.sql("SELECT max(seq) FROM audit_log").query(Long.class).single());
        deleteAuditEntry("payment:" + paymentId);

        assertThat(reconcile().mismatches()).containsExactly(
                new Mismatch(Check.MISSING_AUDIT_ENTRY, "payment:" + paymentId, "no PAYMENT_COMPLETED audit entry"));
    }

    @Test
    void deletingAnOlderAuditEntryBreaksTheChainToo() {
        long seq = auditSeq("account:" + a);
        deleteAuditEntry("account:" + a);

        assertThat(reconcile().mismatches()).extracting(Mismatch::check, Mismatch::subject).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple(Check.MISSING_AUDIT_ENTRY, "account:" + a),
                org.assertj.core.groups.Tuple.tuple(Check.AUDIT_CHAIN_BROKEN, "audit:" + (seq + 1)));
    }

    @Test
    void theMismatchesAreRecordedWithTheRun() {
        jdbc.sql("DELETE FROM outbox WHERE payment_id = :p").param("p", paymentId).update();

        var report = reconcile();
        var stored = jdbc.sql("SELECT status, mismatch_count FROM reconciliation_runs WHERE id = :id")
                .param("id", report.runId()).query((rs, n) -> rs.getString(1) + "/" + rs.getLong(2)).single();
        var rows = jdbc.sql("SELECT check_name || ' ' || subject FROM reconciliation_mismatches WHERE run_id = :id")
                .param("id", report.runId()).query(String.class).list();

        assertThat(stored).isEqualTo("MISMATCHES/1");
        assertThat(rows).containsExactly("MISSING_EVENT payment:" + paymentId);
    }
}
