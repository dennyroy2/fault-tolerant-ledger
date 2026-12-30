package com.dennyroy.ledger_service.audit;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Appends to the audit chain (Step 27, D23).
 *
 * Always called inside the transaction that makes the change being recorded,
 * so the entry commits or rolls back with it: no change without its entry,
 * and no entry for a change that didn't happen. A crash at any point leaves
 * both or neither.
 *
 * Appends are serialized by a transaction-level advisory lock, held until
 * commit. The next appender only gets the lock after this transaction
 * committed (or rolled back), so it always reads the real head and the chain
 * can't fork. Callers append as their last write, so the lock is held only
 * for the insert and the commit.
 */
@Component
public class AuditLog {

    /** Advisory lock key for "the audit chain head". Arbitrary, but must be unique in this database. */
    static final long CHAIN_LOCK = 0x4155_4449_54L;   // "AUDIT"

    public static final String ACCOUNT_OPENED = "ACCOUNT_OPENED";
    public static final String PAYMENT_COMPLETED = "PAYMENT_COMPLETED";

    private final JdbcClient jdbc;
    private final AuditHasher hasher;

    public AuditLog(JdbcClient jdbc, AuditHasher hasher) {
        this.jdbc = jdbc;
        this.hasher = hasher;
    }

    private record Head(long seq, byte[] hash) {
    }

    /** Appends one entry and returns its seq. Must run inside the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long append(String actor, String action, String subject, String details) {
        jdbc.sql("SELECT pg_advisory_xact_lock(:key)").param("key", CHAIN_LOCK).query().singleRow();

        List<Head> head = jdbc.sql("SELECT seq, hash FROM audit_log ORDER BY seq DESC LIMIT 1")
                .query((rs, n) -> new Head(rs.getLong(1), rs.getBytes(2)))
                .list();
        long seq = head.isEmpty() ? 1 : head.getFirst().seq() + 1;
        byte[] prevHash = head.isEmpty() ? AuditHasher.GENESIS_PREV_HASH : head.getFirst().hash();
        Instant now = AuditHasher.storable(Instant.now());

        byte[] hash = hasher.hash(seq, now, actor, action, subject, details, prevHash);
        jdbc.sql("""
                INSERT INTO audit_log (seq, occurred_at, actor, action, subject, details, prev_hash, hash)
                VALUES (:seq, :at, :actor, :action, :subject, :details, :prev, :hash)""")
                .param("seq", seq)
                .param("at", Timestamp.from(now))
                .param("actor", actor)
                .param("action", action)
                .param("subject", subject)
                .param("details", details)
                .param("prev", prevHash)
                .param("hash", hash)
                .update();
        return seq;
    }
}
