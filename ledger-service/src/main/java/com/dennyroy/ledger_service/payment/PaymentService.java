package com.dennyroy.ledger_service.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.dennyroy.ledger_service.account.Account;
import com.dennyroy.ledger_service.account.AccountRepository;
import com.dennyroy.ledger_service.audit.AuditLog;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.limits.SendingLimitExceededException;
import com.dennyroy.ledger_service.limits.SendingLimits;
import com.dennyroy.ledger_service.limits.SendingWindow;
import com.dennyroy.ledger_service.payment.IdempotencyKeyRepository.StoredKey;
import com.dennyroy.ledger_service.web.NotAccountOwnerException;
import com.dennyroy.ledger_service.web.NotFoundException;

/**
 * Payment logic.
 *
 * Step 18: balances are changed under row locks taken in a fixed order.
 * Step 19: each (client, requestId) moves money at most once; repeats get
 * the stored result.
 * Step 20: the PaymentCompleted event is written to the outbox in the same
 * transaction, and the outbox relay publishes it.
 * Step 25: only the client that owns the sending account can move money out
 * of it. Anyone may pay into any account.
 * Step 27: each completed payment appends an entry to the audit chain, as
 * the transaction's last write.
 * Step 30: a payment may not take the sender over its daily or per-minute
 * sending limit (D26).
 */
@Service
public class PaymentService {

    private final AccountRepository accounts;
    private final PaymentRepository payments;
    private final LedgerEntryRepository entries;
    private final IdempotencyKeyRepository keys;
    private final PaymentEvents events;
    private final TransactionTemplate tx;
    private final AuditLog audit;
    private final SendingLimits limits;

    public PaymentService(
            AccountRepository accounts,
            PaymentRepository payments,
            LedgerEntryRepository entries,
            IdempotencyKeyRepository keys,
            PaymentEvents events,
            TransactionTemplate tx,
            AuditLog audit,
            SendingLimits limits) {
        this.accounts = accounts;
        this.payments = payments;
        this.entries = entries;
        this.keys = keys;
        this.events = events;
        this.tx = tx;
        this.audit = audit;
        this.limits = limits;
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

        // All the work is one transaction: the key, the balances, the payment,
        // its lines and its outbox event commit together or not at all. There
        // is nothing left to do after the commit, so there's no window for a
        // crash to lose anything.
        Outcome outcome = tx.execute(status -> applyOnce(clientId, request));

        if (outcome.refusal() != null) {
            throw outcome.refusal();
        }
        return outcome.result();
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

        // Step 25: the caller must own the account the money leaves. Thrown
        // inside the transaction, so it rolls back like a 404: nothing moves
        // and the idempotency key is released (it was the caller's mistake,
        // not an outcome worth replaying).
        if (!from.ownerClient().equals(clientId)) {
            throw new NotAccountOwnerException(fromId);
        }

        // Step 30: the sending limits. Checked under the sender's row lock,
        // like the balance, and for the same reason: every payment out of
        // this account takes this lock, so they pass this point one at a
        // time. Each sees every earlier one committed, and the next can't
        // start counting until this one commits. Two concurrent payments can
        // never both squeeze into the last slot.
        // A refusal is thrown, so the transaction rolls back and the
        // idempotency key is freed: unlike insufficient funds, the same
        // request may be fine later, once older payments leave the window.
        SendingWindow window = payments.sendingWindow(fromId);
        checkLimits(from, window, amount);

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

        Payment payment = payments.insertCompleted(request.requestId(), fromId, toId, amount, window.at());

        // Two lines summing to zero (invariant 3).
        entries.insertPaymentLine(fromId, payment.id(), -amount);
        entries.insertPaymentLine(toId, payment.id(), amount);

        keys.recordCompleted(clientId, request.requestId(), payment.id());

        // Step 20: the event goes into the outbox in this same transaction.
        // A replay (above) never gets here, so it never adds a second event.
        events.enqueue(PaymentCompletedEvent.from(payment));

        // Step 27: the audit entry, last, because it takes the chain lock and
        // holds it until commit. Replays and refusals record nothing: they
        // change nothing.
        audit.append(clientId, AuditLog.PAYMENT_COMPLETED, "payment:" + payment.id(),
                "requestId=" + request.requestId() + " from=" + fromId + " to=" + toId + " amount=" + amount);
        return Outcome.paid(payment, false);
    }

    private void checkLimits(Account from, SendingWindow window, long amount) {
        int perMinute = limits.perMinuteFor(from);
        if (window.paymentsLastMinute() >= perMinute) {
            // The window frees a slot when its oldest payment turns 60 seconds old.
            long millis = window.oldestInLastMinute().plusMinutes(1).toInstant().toEpochMilli()
                    - window.at().toInstant().toEpochMilli();
            long retryAfter = Math.max(1, (millis + 999) / 1000);
            throw SendingLimitExceededException.velocity(from.id(), perMinute, window.paymentsLastMinute(), retryAfter);
        }
        long daily = limits.dailyFor(from);
        // Written as a subtraction so it can't overflow (both are bounded, but still).
        if (amount > daily - window.sentLastDay()) {
            throw SendingLimitExceededException.daily(from.id(), daily, window.sentLastDay(), amount);
        }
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
