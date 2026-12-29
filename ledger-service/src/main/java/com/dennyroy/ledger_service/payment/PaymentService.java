package com.dennyroy.ledger_service.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.account.Account;
import com.dennyroy.ledger_service.account.AccountRepository;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.payment.IdempotencyKeyRepository.StoredKey;
import com.dennyroy.ledger_service.web.NotFoundException;

/**
 * Payment logic.
 *
 * Step 18: balances are changed under row locks taken in a fixed order.
 * Step 19: each (client, requestId) moves money at most once; repeats get
 * the stored result. The remaining "v1 flaw" (the event) is fixed in Step 20.
 */
@Service
public class PaymentService {

    private final AccountRepository accounts;
    private final PaymentRepository payments;
    private final LedgerEntryRepository entries;
    private final IdempotencyKeyRepository keys;
    private final PaymentEventPublisher events;
    private final TransactionTemplate tx;

    public PaymentService(
            AccountRepository accounts,
            PaymentRepository payments,
            LedgerEntryRepository entries,
            IdempotencyKeyRepository keys,
            PaymentEventPublisher events,
            TransactionTemplate tx) {
        this.accounts = accounts;
        this.payments = payments;
        this.entries = entries;
        this.keys = keys;
        this.events = events;
        this.tx = tx;
    }

    /**
     * What the transaction decided: either a payment (new or replayed), or a
     * refusal for insufficient funds. The refusal is returned rather than
     * thrown inside the transaction, because throwing would roll back the
     * idempotency key that records it.
     */
    private record Outcome(PaymentResult result, InsufficientFundsException refusal) {
        static Outcome paid(Payment payment, boolean replayed) {
            return new Outcome(new PaymentResult(payment, replayed), null);
        }

        static Outcome refused(InsufficientFundsException refusal) {
            return new Outcome(null, refusal);
        }
    }

    public PaymentResult pay(String clientId, CreatePaymentRequest request) {
        if (request.fromAccountId().equals(request.toAccountId())) {
            throw new InvalidPaymentException("fromAccountId and toAccountId must be different accounts");
        }

        // 1. Database work in one transaction: the key, the balances, the
        //    payment and its lines all commit together or not at all.
        Outcome outcome = tx.execute(status -> applyOnce(clientId, request));

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }

        // 2. Publish AFTER the commit, and only for a payment made just now,
        //    never for a replay (its event was already sent the first time).
        //    v1 flaw: a crash right here leaves a committed payment with no
        //    event (invariant 6). See Step 20.
        PaymentResult result = outcome.result();
        if (!result.replayed()) {
            events.publish(PaymentCompletedEvent.from(result.payment()));
        }
        return result;
    }

    private Outcome applyOnce(String clientId, CreatePaymentRequest request) {
        // Step 19: claim the idempotency key first, before touching any
        // account. If an identical request is in flight, this waits for it to
        // finish, then reports the key as taken.
        if (!keys.claim(clientId, request)) {
            StoredKey stored = keys.find(clientId, request.requestId())
                    .orElseThrow(() -> new IllegalStateException("idempotency key vanished: " + request.requestId()));
            return replay(stored, request);
        }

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
            // Stored, so a retry of this request gets the same 422 even if
            // the account is topped up in the meantime.
            keys.recordInsufficientFunds(clientId, request.requestId(), from.balance());
            return Outcome.refused(new InsufficientFundsException(fromId, from.balance(), amount));
        }

        // Relative updates (balance = balance + delta). With the locks held,
        // absolute writes would also be correct, but relative ones can never
        // overwrite a change made by someone else.
        accounts.adjustBalance(fromId, -amount);
        accounts.adjustBalance(toId, amount);

        Payment payment = payments.insertCompleted(request.requestId(), fromId, toId, amount);

        // Two lines summing to zero (invariant 3).
        entries.insertPaymentLine(fromId, payment.id(), -amount);
        entries.insertPaymentLine(toId, payment.id(), amount);

        keys.recordCompleted(clientId, request.requestId(), payment.id());
        return Outcome.paid(payment, false);
    }

    /** Answers a repeated request from what the first one stored. Moves no money. */
    private Outcome replay(StoredKey stored, CreatePaymentRequest request) {
        if (!stored.sameRequestAs(request)) {
            throw new IdempotencyKeyReusedException(request.requestId());
        }
        return switch (stored.outcome()) {
            case "COMPLETED" -> Outcome.paid(
                    payments.findById(stored.paymentId()).orElseThrow(), true);
            case "INSUFFICIENT_FUNDS" -> Outcome.refused(new InsufficientFundsException(
                    stored.fromAccountId(), stored.availableBalance(), stored.amount(), true));
            default -> throw new IllegalStateException("unknown outcome " + stored.outcome());
        };
    }

    private Account lockAccount(long id) {
        return accounts.findByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
    }
}
