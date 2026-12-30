package com.dennyroy.ledger_service.account;

import java.time.OffsetDateTime;
import java.util.List;

import com.dennyroy.ledger_service.ledger.LedgerEntry;

/** Response of the account endpoints: current balance plus the most recent ledger lines. */
public record AccountResponse(
        long id,
        String ownerClient,
        String accountNumber,
        long balance,
        OffsetDateTime createdAt,
        List<Entry> recentEntries) {

    public record Entry(long id, Long paymentId, String kind, long amount, OffsetDateTime createdAt) {

        static Entry from(LedgerEntry e) {
            return new Entry(e.id(), e.paymentId(), e.kind(), e.amount(), e.createdAt());
        }
    }

    /** {@code accountNumber} is the decrypted number (or null); the response never carries ciphertext. */
    static AccountResponse from(Account account, String accountNumber, List<LedgerEntry> entries) {
        return new AccountResponse(
                account.id(),
                account.ownerClient(),
                accountNumber,
                account.balance(),
                account.createdAt(),
                entries.stream().map(Entry::from).toList());
    }
}
