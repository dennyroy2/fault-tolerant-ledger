package com.dennyroy.ledger_service.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.account.Account;
import com.dennyroy.ledger_service.account.AccountRepository;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.web.NotFoundException;

/**
 * v1 payment logic: deliberately naive (D12). See the comments marked
 * "v1 flaw" for what the crash harness is expected to catch.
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

        // v1 flaw: plain reads, no row locks. Two concurrent payments can both
        // read the same balance here...
        Account from = findAccount(request.fromAccountId());
        Account to = findAccount(request.toAccountId());

        // ...both pass this check (check-then-act race → overdraft, invariant 5)...
        if (from.balance() < amount) {
            throw new InsufficientFundsException(from.id(), from.balance(), amount);
        }

        // ...and both write an absolute balance computed from the stale read,
        // so one update overwrites the other (lost update → money created or
        // destroyed, invariants 1 and 4). Fixed with row locks in Step 18.
        accounts.setBalance(from.id(), from.balance() - amount);
        accounts.setBalance(to.id(), to.balance() + amount);

        // v1 flaw: requestId isn't checked for duplicates, so a retry moves
        // the money again (invariant 2). Fixed in Step 19.
        Payment payment = payments.insertCompleted(request.requestId(), from.id(), to.id(), amount);

        // Two lines summing to zero (invariant 3).
        entries.insertPaymentLine(from.id(), payment.id(), -amount);
        entries.insertPaymentLine(to.id(), payment.id(), amount);

        return payment;
    }

    private Account findAccount(long id) {
        return accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
    }
}
