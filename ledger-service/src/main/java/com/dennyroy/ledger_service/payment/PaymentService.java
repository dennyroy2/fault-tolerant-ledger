package com.dennyroy.ledger_service.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.account.Account;
import com.dennyroy.ledger_service.account.AccountRepository;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.web.NotFoundException;

/**
 * Payment logic. Step 18 fixed the balance races (row locks taken in a fixed
 * order). The remaining comments marked "v1 flaw" are fixed in Steps 19–20.
 */
@Service
public class PaymentService {

    private final AccountRepository accounts;
    private final PaymentRepository payments;
    private final LedgerEntryRepository entries;
    private final PaymentEventPublisher events;
    private final TransactionTemplate tx;

    public PaymentService(
            AccountRepository accounts,
            PaymentRepository payments,
            LedgerEntryRepository entries,
            PaymentEventPublisher events,
            TransactionTemplate tx) {
        this.accounts = accounts;
        this.payments = payments;
        this.entries = entries;
        this.events = events;
        this.tx = tx;
    }

    public Payment pay(CreatePaymentRequest request) {
        if (request.fromAccountId().equals(request.toAccountId())) {
            throw new InvalidPaymentException("fromAccountId and toAccountId must be different accounts");
        }

        // 1. Database work in one transaction. TransactionTemplate makes the
        //    commit boundary explicit: when execute() returns, it's committed.
        Payment payment = tx.execute(status -> applyInDatabase(request));

        // 2. Publish AFTER the commit. v1 flaw: a crash right here leaves a
        //    committed payment with no event (invariant 6). See Step 20.
        events.publish(PaymentCompletedEvent.from(payment));

        return payment;
    }

    private Payment applyInDatabase(CreatePaymentRequest request) {
        long amount = request.amount();
        long fromId = request.fromAccountId();
        long toId = request.toAccountId();

        // Step 18: lock both account rows before reading the balance we check.
        // Always lock the lower id first. If A→B locked A then B while B→A
        // locked B then A, each could hold the row the other is waiting for
        // (a deadlock). With one global order, whoever gets the first lock
        // goes first and the other waits behind it, so a cycle can't form.
        Account first = lockAccount(Math.min(fromId, toId));
        Account second = lockAccount(Math.max(fromId, toId));
        Account from = first.id() == fromId ? first : second;

        // Safe now: no other transaction can change this balance until we
        // commit, so the value we check is the value we update.
        if (from.balance() < amount) {
            throw new InsufficientFundsException(from.id(), from.balance(), amount);
        }

        // Relative updates (balance = balance + delta). With the locks held,
        // absolute writes would also be correct, but relative ones can never
        // overwrite a change made by someone else.
        accounts.adjustBalance(fromId, -amount);
        accounts.adjustBalance(toId, amount);

        // v1 flaw: requestId isn't checked for duplicates, so a retry moves
        // the money again (invariant 2). Fixed in Step 19.
        Payment payment = payments.insertCompleted(request.requestId(), fromId, toId, amount);

        // Two lines summing to zero (invariant 3).
        entries.insertPaymentLine(fromId, payment.id(), -amount);
        entries.insertPaymentLine(toId, payment.id(), amount);

        return payment;
    }

    private Account lockAccount(long id) {
        return accounts.findByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
    }
}
