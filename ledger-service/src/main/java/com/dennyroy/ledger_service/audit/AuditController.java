package com.dennyroy.ledger_service.audit;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /audit/verification}: walks the audit chain and reports where
 * it breaks (Step 27). Needs the {@code audit:read} scope. Always 200 when
 * the walk completes; {@code intact} says whether the chain holds.
 */
@RestController
public class AuditController {

    private final AuditChainVerifier verifier;

    public AuditController(AuditChainVerifier verifier) {
        this.verifier = verifier;
    }

    @GetMapping("/audit/verification")
    AuditVerification verify() {
        return verifier.verify();
    }
}
