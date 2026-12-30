package com.dennyroy.ledger_service.audit;

import java.time.Instant;

/** A row of {@code audit_log} (Step 27, D23). */
public record AuditEntry(
        long seq,
        Instant occurredAt,
        String actor,
        String action,
        String subject,
        String details,
        byte[] prevHash,
        byte[] hash) {
}
