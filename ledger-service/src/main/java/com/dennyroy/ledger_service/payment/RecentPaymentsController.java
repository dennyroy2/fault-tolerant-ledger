package com.dennyroy.ledger_service.payment;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Step 34: the most recent payments across every account, newest first.
 * Needs {@code audit:read}, the operator's read-everything scope (with the
 * audit verification and reconciliation endpoints), not {@code accounts:read},
 * which only ever shows a caller its own accounts.
 * <pre>
 *   GET /payments/recent?limit=20     1 to 100, default 20
 * </pre>
 */
@RestController
public class RecentPaymentsController {

    public static final int MAX_LIMIT = 100;

    private final PaymentRepository payments;

    public RecentPaymentsController(PaymentRepository payments) {
        this.payments = payments;
    }

    public record RecentPayments(int limit, List<RecentPayment> payments) {
    }

    @GetMapping("/payments/recent")
    RecentPayments recent(@RequestParam(defaultValue = "20") @Min(1) @Max(MAX_LIMIT) int limit) {
        return new RecentPayments(limit, payments.recent(limit));
    }
}
