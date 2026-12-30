package com.dennyroy.ledger_service.audit;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.audit.AuditVerification.Break;
import com.dennyroy.ledger_service.audit.AuditVerification.Problem;

/**
 * Walks the whole audit chain from seq 1 and reports every entry where it
 * breaks (Step 27, D23). For each entry it checks, in this order:
 * <ol>
 *   <li>seq is one more than the previous entry's (else SEQUENCE_GAP);</li>
 *   <li>prev_hash equals the previous entry's stored hash (else PREVIOUS_ENTRY_MISMATCH);</li>
 *   <li>recomputing the HMAC over its fields gives its stored hash (else CONTENT_CHANGED).</li>
 * </ol>
 * An entry edited in place shows up as CONTENT_CHANGED on exactly that entry.
 * If the editor also overwrote its hash (without the key they can't make it
 * valid), it's still CONTENT_CHANGED there.
 *
 * Reads in pages of {@link #PAGE} by seq, so memory stays flat however long
 * the chain is. Not transactional on purpose: entries appended while it runs
 * are simply checked too, since they extend the chain it already walked.
 */
@Component
public class AuditChainVerifier {

    static final int PAGE = 1_000;
    static final int MAX_BREAKS = 100;

    private final JdbcClient jdbc;
    private final AuditHasher hasher;

    public AuditChainVerifier(JdbcClient jdbc, AuditHasher hasher) {
        this.jdbc = jdbc;
        this.hasher = hasher;
    }

    public AuditVerification verify() {
        List<Break> breaks = new ArrayList<>();
        boolean truncated = false;
        long checked = 0;
        long prevSeq = 0;
        byte[] prevHash = AuditHasher.GENESIS_PREV_HASH;

        while (true) {
            List<AuditEntry> page = jdbc.sql("""
                    SELECT seq, occurred_at, actor, action, subject, details, prev_hash, hash
                    FROM audit_log WHERE seq > :after ORDER BY seq LIMIT :limit""")
                    .param("after", prevSeq)
                    .param("limit", PAGE)
                    .query((rs, n) -> new AuditEntry(
                            rs.getLong("seq"),
                            rs.getTimestamp("occurred_at").toInstant(),
                            rs.getString("actor"),
                            rs.getString("action"),
                            rs.getString("subject"),
                            rs.getString("details"),
                            rs.getBytes("prev_hash"),
                            rs.getBytes("hash")))
                    .list();
            if (page.isEmpty()) {
                break;
            }
            for (AuditEntry e : page) {
                Break b = check(e, prevSeq, prevHash);
                if (b != null) {
                    if (breaks.size() < MAX_BREAKS) {
                        breaks.add(b);
                    } else {
                        truncated = true;
                    }
                }
                checked++;
                prevSeq = e.seq();
                prevHash = e.hash();   // the next entry must point at what's stored here
            }
        }

        return new AuditVerification(
                breaks.isEmpty() && !truncated,
                checked,
                checked == 0 ? null : prevSeq,
                checked == 0 ? null : HexFormat.of().formatHex(prevHash),
                List.copyOf(breaks),
                truncated);
    }

    private Break check(AuditEntry e, long prevSeq, byte[] prevHash) {
        if (e.seq() != prevSeq + 1) {
            return new Break(e.seq(), Problem.SEQUENCE_GAP,
                    "expected seq " + (prevSeq + 1) + " after " + prevSeq + "; entries are missing");
        }
        if (!MessageDigest.isEqual(e.prevHash(), prevHash)) {
            return new Break(e.seq(), Problem.PREVIOUS_ENTRY_MISMATCH,
                    "prev_hash doesn't match entry " + prevSeq + "'s hash");
        }
        if (!MessageDigest.isEqual(hasher.hash(e), e.hash())) {
            return new Break(e.seq(), Problem.CONTENT_CHANGED,
                    "fields don't match the stored hash; this entry was altered");
        }
        return null;
    }
}
