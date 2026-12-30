package com.dennyroy.ledger_service.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.audit.AuditVerification.Problem;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Step 27: the tamper-evident audit log. Every state change appends an entry
 * in its own transaction; the verifier walks the chain and names exactly the
 * entry where it breaks.
 *
 * The tamper tests change rows directly in PostgreSQL, as someone with
 * database access would, then put them back, so the chain is intact again
 * for every other test sharing this database.
 */
class AuditLogTests extends IntegrationTestSupport {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    AuditChainVerifier verifier;

    private record Row(long seq, String actor, String action, String subject, String details) {
    }

    private Row entry(String subject) {
        return jdbc.sql("SELECT seq, actor, action, subject, details FROM audit_log WHERE subject = :s")
                .param("s", subject)
                .query(Row.class)
                .single();
    }

    private long count() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Long.class).single();
    }

    private Map<String, Object> pay(long from, long to, long amount) {
        var response = post("/payments", Map.of("requestId", "audit-" + UUID.randomUUID(),
                "fromAccountId", from, "toAccountId", to, "amount", amount));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return response.getBody();
    }

    /** Runs SQL the append-only trigger would refuse, as the table owner can by switching it off. */
    private void asTableOwner(Runnable change) {
        jdbc.sql("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_update_or_delete").update();
        try {
            change.run();
        } finally {
            jdbc.sql("ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_update_or_delete").update();
        }
    }

    @Test
    void openingAnAccountAndPayingEachAppendOneEntry() {
        long before = count();
        long a = createAccount(10_000);
        long b = createAccount(0);
        long paymentId = ((Number) pay(a, b, 1_234).get("id")).longValue();

        assertThat(count()).isEqualTo(before + 3);
        Row opened = entry("account:" + a);
        assertThat(opened.actor()).isEqualTo(TEST_CLIENT);
        assertThat(opened.action()).isEqualTo("ACCOUNT_OPENED");
        assertThat(opened.details()).isEqualTo("openingBalance=10000 accountNumber=false");
        Row payment = entry("payment:" + paymentId);
        assertThat(payment.actor()).isEqualTo(TEST_CLIENT);
        assertThat(payment.action()).isEqualTo("PAYMENT_COMPLETED");
        assertThat(payment.details()).contains("from=" + a, "to=" + b, "amount=1234");
        assertThat(verifier.verify().intact()).isTrue();
    }

    @Test
    void theAccountNumberNeverGoesIntoTheAuditLog() {
        var created = post("/accounts", Map.of("openingBalance", 0, "accountNumber", "NL91ABNA0417164300"));
        long id = ((Number) created.getBody().get("id")).longValue();

        assertThat(entry("account:" + id).details())
                .isEqualTo("openingBalance=0 accountNumber=true")
                .doesNotContain("NL91ABNA0417164300");
    }

    @Test
    void replaysAndRefusalsAppendNothing() {
        long a = createAccount(100);
        long b = createAccount(0);
        var body = Map.of("requestId", "audit-" + UUID.randomUUID(), "fromAccountId", a, "toAccountId", b, "amount", 50);
        assertThat(post("/payments", body).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long after = count();

        post("/payments", body);                                                   // replay
        post("/payments", Map.of("requestId", "audit-" + UUID.randomUUID(),
                "fromAccountId", a, "toAccountId", b, "amount", 1_000_000));       // 422
        long other = createAccountAs("someone-else", 100);
        long afterOther = count();
        post("/payments", Map.of("requestId", "audit-" + UUID.randomUUID(),
                "fromAccountId", other, "toAccountId", b, "amount", 1));          // 403

        assertThat(afterOther).isEqualTo(after + 1);   // only the account opening
        assertThat(count()).isEqualTo(afterOther);
    }

    @Test
    void theApplicationsConnectionCannotChangeOrRemoveEntries() {
        createAccount(1);

        assertThatThrownBy(() -> jdbc.sql("UPDATE audit_log SET details = 'x' WHERE seq = 1").update())
                .hasMessageContaining("audit_log is append-only: UPDATE");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM audit_log WHERE seq = 1").update())
                .hasMessageContaining("audit_log is append-only: DELETE");
        assertThatThrownBy(() -> jdbc.sql("TRUNCATE audit_log").update())
                .hasMessageContaining("audit_log is append-only: TRUNCATE");
    }

    @Test
    void editingOneOldEntryIsReportedAtExactlyThatEntry() {
        // The roadmap's success test: change one old entry's amount directly
        // in the database. The verifier names that entry and nothing else.
        long a = createAccount(10_000);
        long b = createAccount(0);
        long paymentId = ((Number) pay(a, b, 100).get("id")).longValue();
        for (int i = 0; i < 5; i++) {
            pay(a, b, 1);   // later entries, so the edited one is "old"
        }
        Row original = entry("payment:" + paymentId);
        assertThat(verifier.verify().intact()).isTrue();

        asTableOwner(() -> jdbc.sql("UPDATE audit_log SET details = :d WHERE seq = :seq")
                .param("d", original.details().replace("amount=100", "amount=1"))
                .param("seq", original.seq())
                .update());
        AuditVerification result;
        try {
            result = verifier.verify();
        } finally {
            asTableOwner(() -> jdbc.sql("UPDATE audit_log SET details = :d WHERE seq = :seq")
                    .param("d", original.details()).param("seq", original.seq()).update());
        }

        assertThat(result.intact()).isFalse();
        assertThat(result.breaks()).singleElement().satisfies(br -> {
            assertThat(br.seq()).isEqualTo(original.seq());
            assertThat(br.problem()).isEqualTo(Problem.CONTENT_CHANGED);
        });
        assertThat(verifier.verify().intact()).as("intact again once restored").isTrue();
    }

    @Test
    void recomputingThePlainHashDoesNotHideAnEdit() {
        // An attacker who edits an entry and writes a fresh SHA-256 into its
        // hash column still fails: the hash is an HMAC under a key they don't
        // have. The edit is still reported at that entry.
        long a = createAccount(500);
        Row original = entry("account:" + a);
        byte[] originalHash = jdbc.sql("SELECT hash FROM audit_log WHERE seq = :s").param("s", original.seq())
                .query(byte[].class).single();

        asTableOwner(() -> jdbc.sql("""
                UPDATE audit_log SET details = 'openingBalance=999999 accountNumber=false',
                       hash = sha256(convert_to('openingBalance=999999', 'UTF8')) WHERE seq = :s""")
                .param("s", original.seq()).update());
        AuditVerification result;
        try {
            result = verifier.verify();
        } finally {
            asTableOwner(() -> jdbc.sql("UPDATE audit_log SET details = :d, hash = :h WHERE seq = :s")
                    .param("d", original.details()).param("h", originalHash).param("s", original.seq()).update());
        }

        assertThat(result.breaks()).first().satisfies(br -> {
            assertThat(br.seq()).isEqualTo(original.seq());
            assertThat(br.problem()).isEqualTo(Problem.CONTENT_CHANGED);
        });
        assertThat(verifier.verify().intact()).isTrue();
    }

    @Test
    void deletingAnEntryIsReportedAtTheEntryAfterTheGap() {
        createAccount(1);
        long b = createAccount(2);
        createAccount(3);
        long deletedSeq = entry("account:" + b).seq();
        var row = jdbc.sql("SELECT occurred_at, prev_hash, hash FROM audit_log WHERE seq = :s").param("s", deletedSeq)
                .query((rs, n) -> new Object[] {rs.getTimestamp(1), rs.getBytes(2), rs.getBytes(3)}).single();
        Row deleted = entry("account:" + b);

        asTableOwner(() -> jdbc.sql("DELETE FROM audit_log WHERE seq = :s").param("s", deletedSeq).update());
        AuditVerification result;
        try {
            result = verifier.verify();
        } finally {
            jdbc.sql("""
                    INSERT INTO audit_log (seq, occurred_at, actor, action, subject, details, prev_hash, hash)
                    VALUES (:seq, :at, :actor, :action, :subject, :details, :prev, :hash)""")
                    .param("seq", deletedSeq).param("at", row[0]).param("actor", deleted.actor())
                    .param("action", deleted.action()).param("subject", deleted.subject())
                    .param("details", deleted.details()).param("prev", row[1]).param("hash", row[2]).update();
        }

        assertThat(result.breaks()).singleElement().satisfies(br -> {
            assertThat(br.seq()).isEqualTo(deletedSeq + 1);
            assertThat(br.problem()).isEqualTo(Problem.SEQUENCE_GAP);
        });
        assertThat(verifier.verify().intact()).isTrue();
    }

    @Test
    void concurrentPaymentsStillFormOneUnbrokenChain() throws Exception {
        // 200 payments from 16 threads across 4 accounts: the chain lock
        // serializes the appends, so seq has no gaps and no forks.
        List<Long> ids = IntStream.range(0, 4).mapToObj(i -> createAccount(1_000_000)).toList();
        long before = count();
        try (var pool = Executors.newFixedThreadPool(16)) {
            var futures = IntStream.range(0, 200).mapToObj(i -> pool.submit(() ->
                    pay(ids.get(i % 4), ids.get((i + 1) % 4), 1))).toList();
            for (var f : futures) {
                f.get();
            }
        }

        AuditVerification result = verifier.verify();
        assertThat(count()).isEqualTo(before + 200);
        assertThat(result.intact()).isTrue();
        assertThat(result.headSeq()).isEqualTo(result.entriesChecked());
    }

    @Test
    void theVerificationEndpointNeedsTheAuditScope() {
        createAccount(1);

        var withScope = getWithToken("/audit/verification",
                TestTokens.token("auditor").scopes(TestTokens.AUDIT_READ).encode());
        var withoutScope = getWithToken("/audit/verification",
                TestTokens.token("payment-client").scopes(TestTokens.PAYMENTS_WRITE, TestTokens.ACCOUNTS_READ).encode());

        assertThat(withScope.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withScope.getBody()).containsEntry("intact", true).containsKey("headHash");
        assertThat(withoutScope.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
