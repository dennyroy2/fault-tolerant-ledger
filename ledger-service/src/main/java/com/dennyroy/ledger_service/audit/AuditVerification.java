package com.dennyroy.ledger_service.audit;

import java.util.List;

/**
 * What {@link AuditChainVerifier} found (Step 27). {@code breaks} lists every
 * entry where the chain doesn't hold, in order; empty means intact.
 * {@code headHash} (hex) is the hash of the last entry: write it down
 * somewhere else, and a later verification proves nothing before it changed
 * (D23).
 */
public record AuditVerification(
        boolean intact,
        long entriesChecked,
        Long headSeq,
        String headHash,
        List<Break> breaks,
        boolean breaksTruncated) {

    /** One place the chain breaks: the entry's seq and what's wrong with it. */
    public record Break(long seq, Problem problem, String detail) {
    }

    public enum Problem {
        /** The entry's fields no longer produce its stored hash: it was edited. */
        CONTENT_CHANGED,
        /** The entry's prev_hash isn't the previous entry's hash: something before it was edited, removed or reordered. */
        PREVIOUS_ENTRY_MISMATCH,
        /** seq doesn't follow the previous entry's seq: entries were removed (or inserted out of order). */
        SEQUENCE_GAP
    }
}
