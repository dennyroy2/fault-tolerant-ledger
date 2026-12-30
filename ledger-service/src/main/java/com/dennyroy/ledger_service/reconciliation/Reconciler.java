package com.dennyroy.ledger_service.reconciliation;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.audit.AuditChainVerifier;
import com.dennyroy.ledger_service.audit.AuditVerification;
import com.dennyroy.ledger_service.reconciliation.Mismatch.Check;

/**
 * Checks that the ledger agrees with itself and with what it announced
 * (Step 29, D25). Read-only: it never fixes anything, it reports.
 *
 * Every check reads <b>one REPEATABLE READ snapshot</b>. Payments commit
 * their balances, ledger lines, outbox event and audit entry together, so in
 * a single snapshot either all of a payment is visible or none of it is.
 * Payments committing while the run is going can't show up as false
 * mismatches. Without the snapshot, a balance read before a payment
 * committed and its lines read after it would look like a mismatch.
 */
@Component
public class Reconciler {

    /** At most this many mismatches per check are kept in a report (all are counted). */
    static final int MAX_PER_CHECK = 1_000;

    private final JdbcClient jdbc;
    private final AuditChainVerifier auditVerifier;
    private final TransactionTemplate snapshot;
    private final Duration publishGrace;

    public Reconciler(JdbcClient jdbc, AuditChainVerifier auditVerifier, PlatformTransactionManager txManager,
            @Value("${ledger.reconciliation.publish-grace:PT5M}") Duration publishGrace) {
        this.jdbc = jdbc;
        this.auditVerifier = auditVerifier;
        this.publishGrace = publishGrace;
        this.snapshot = new TransactionTemplate(txManager);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
    }

    public ReconciliationReport check(String trigger) {
        Instant started = Instant.now();
        return snapshot.execute(status -> {
            var found = new Found();

            long accounts = count("SELECT count(*) FROM accounts");
            long payments = count("SELECT count(*) FROM payments");
            long events = count("SELECT count(*) FROM outbox");

            conservation(found);
            balancesMatchLines(found);
            noNegativeBalances(found);
            paymentsAreBalanced(found);
            everyPaymentHasOneMatchingEvent(found);
            eventsArePublished(found);
            AuditVerification audit = auditVerifier.verify();
            auditChain(found, audit);
            everyChangeIsAudited(found);

            return new ReconciliationReport(null, trigger, started, Instant.now(), found.total == 0,
                    accounts, payments, events, audit.entriesChecked(), found.total, found.byCheck,
                    List.copyOf(found.list));
        });
    }

    // ---- the checks -------------------------------------------------------

    private void conservation(Found found) {
        jdbc.sql("""
                SELECT (SELECT coalesce(sum(balance), 0) FROM accounts),
                       (SELECT coalesce(sum(amount), 0) FROM ledger_entries WHERE kind = 'OPENING_BALANCE')""")
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
                .list()
                .forEach(t -> {
                    if (t[0] != t[1]) {
                        found.add(Check.CONSERVATION, "ledger", "total balance %d != total opening balances %d (%+d)"
                                .formatted(t[0], t[1], t[0] - t[1]));
                    }
                });
    }

    private void balancesMatchLines(Found found) {
        query(found, Check.BALANCE_MISMATCH, """
                SELECT 'account:' || a.id, format('balance %s, ledger lines sum to %s', a.balance, coalesce(sum(e.amount), 0))
                FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
                GROUP BY a.id, a.balance
                HAVING a.balance <> coalesce(sum(e.amount), 0)
                ORDER BY a.id""");
    }

    private void noNegativeBalances(Found found) {
        query(found, Check.NEGATIVE_BALANCE, """
                SELECT 'account:' || id, format('balance %s', balance) FROM accounts WHERE balance < 0 ORDER BY id""");
    }

    private void paymentsAreBalanced(Found found) {
        // Exactly two lines: -amount on the sender, +amount on the receiver.
        query(found, Check.UNBALANCED_PAYMENT, """
                SELECT 'payment:' || p.id,
                       format('%s lines summing to %s; expected -%s on account %s and +%s on account %s',
                              count(e.id), coalesce(sum(e.amount), 0), p.amount, p.from_account_id, p.amount, p.to_account_id)
                FROM payments p LEFT JOIN ledger_entries e ON e.payment_id = p.id
                GROUP BY p.id
                HAVING count(e.id) <> 2
                    OR count(*) FILTER (WHERE e.account_id = p.from_account_id AND e.amount = -p.amount) <> 1
                    OR count(*) FILTER (WHERE e.account_id = p.to_account_id AND e.amount = p.amount) <> 1
                ORDER BY p.id""");
    }

    private void everyPaymentHasOneMatchingEvent(Found found) {
        query(found, Check.MISSING_EVENT, """
                SELECT 'payment:' || p.id, 'no outbox event'
                FROM payments p WHERE NOT EXISTS (SELECT 1 FROM outbox o WHERE o.payment_id = p.id)
                ORDER BY p.id""");
        query(found, Check.DUPLICATE_EVENT, """
                SELECT 'payment:' || payment_id, format('%s outbox events', count(*))
                FROM outbox GROUP BY payment_id HAVING count(*) > 1 ORDER BY payment_id""");
        // The event is what other services act on, so it must say what the
        // payment says. payload is the exact JSON sent (TEXT, D17).
        query(found, Check.EVENT_MISMATCH, """
                SELECT 'payment:' || p.id, format('event %s says %s', o.event_id, o.payload)
                FROM payments p JOIN outbox o ON o.payment_id = p.id
                WHERE (o.payload::jsonb ->> 'paymentId')::bigint IS DISTINCT FROM p.id
                   OR (o.payload::jsonb ->> 'fromAccountId')::bigint IS DISTINCT FROM p.from_account_id
                   OR (o.payload::jsonb ->> 'toAccountId')::bigint IS DISTINCT FROM p.to_account_id
                   OR (o.payload::jsonb ->> 'amount')::bigint IS DISTINCT FROM p.amount
                   OR (o.payload::jsonb ->> 'requestId') IS DISTINCT FROM p.request_id
                ORDER BY p.id""");
    }

    private void eventsArePublished(Found found) {
        jdbc.sql("""
                SELECT 'payment:' || payment_id,
                       format('event %s unpublished for %s', event_id, date_trunc('second', now() - created_at))
                FROM outbox
                WHERE published_at IS NULL AND created_at < now() - make_interval(secs => :graceSeconds)
                ORDER BY id""")
                .param("graceSeconds", publishGrace.toSeconds())
                .query((rs, n) -> {
                    found.add(Check.UNPUBLISHED_EVENT, rs.getString(1), rs.getString(2));
                    return null;
                })
                .list();
    }

    private void auditChain(Found found, AuditVerification audit) {
        for (var b : audit.breaks()) {
            found.add(Check.AUDIT_CHAIN_BROKEN, "audit:" + b.seq(), b.problem() + ": " + b.detail());
        }
        if (audit.breaksTruncated()) {
            found.add(Check.AUDIT_CHAIN_BROKEN, "audit", "more breaks than listed");
        }
    }

    private void everyChangeIsAudited(Found found) {
        query(found, Check.MISSING_AUDIT_ENTRY, """
                SELECT 'account:' || a.id, 'no ACCOUNT_OPENED audit entry' FROM accounts a
                WHERE NOT EXISTS (SELECT 1 FROM audit_log l WHERE l.subject = 'account:' || a.id AND l.action = 'ACCOUNT_OPENED')
                UNION ALL
                SELECT 'payment:' || p.id, 'no PAYMENT_COMPLETED audit entry' FROM payments p
                WHERE NOT EXISTS (SELECT 1 FROM audit_log l WHERE l.subject = 'payment:' || p.id AND l.action = 'PAYMENT_COMPLETED')""");
    }

    // ---- helpers ----------------------------------------------------------

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    /** Runs a query returning (subject, detail) rows; each row is a mismatch. */
    private void query(Found found, Check check, String sql) {
        jdbc.sql(sql).query((rs, n) -> {
            found.add(check, rs.getString(1), rs.getString(2));
            return null;
        }).list();
    }

    private static final class Found {
        final List<Mismatch> list = new ArrayList<>();
        final Map<Check, Long> byCheck = new EnumMap<>(Check.class);
        long total;

        void add(Check check, String subject, String detail) {
            total++;
            long n = byCheck.merge(check, 1L, Long::sum);
            if (n <= MAX_PER_CHECK) {
                list.add(new Mismatch(check, subject, detail));
            }
        }
    }
}
