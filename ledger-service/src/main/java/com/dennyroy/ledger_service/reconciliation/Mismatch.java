package com.dennyroy.ledger_service.reconciliation;

/** One thing that doesn't reconcile (Step 29): which check, about what, and how. */
public record Mismatch(Check check, String subject, String detail) {

    public enum Check {
        /** Total of all balances != total of all opening balances: money appeared or vanished. */
        CONSERVATION,
        /** An account's stored balance != the sum of its ledger lines. */
        BALANCE_MISMATCH,
        /** A balance below zero. */
        NEGATIVE_BALANCE,
        /** A payment without exactly a -amount line on the sender and a +amount line on the receiver. */
        UNBALANCED_PAYMENT,
        /** A payment with no outbox event: nobody downstream will hear of it. */
        MISSING_EVENT,
        /** A payment with more than one outbox event. */
        DUPLICATE_EVENT,
        /** An event whose contents (request id, accounts, amount) differ from its payment. */
        EVENT_MISMATCH,
        /** An event still unpublished after the grace period: the relay is stuck or Kafka is down. */
        UNPUBLISHED_EVENT,
        /** The audit hash chain is broken (D23). */
        AUDIT_CHAIN_BROKEN,
        /** An account or payment with no audit entry. */
        MISSING_AUDIT_ENTRY
    }
}
