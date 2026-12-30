package com.dennyroy.ledger_service.limits;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.account.Account;

/**
 * The two sending limits (Step 30, D26), applied to every account:
 *
 * <ul>
 * <li><b>daily</b>: at most {@code ledger.limits.daily-send-cents} sent in
 * any rolling 24 hours;</li>
 * <li><b>velocity</b>: at most {@code ledger.limits.payments-per-minute}
 * payments sent in any rolling 60 seconds.</li>
 * </ul>
 *
 * An account can have its own, stricter limit of either kind; the service
 * limit is also the most an account may ask for. Only money going out is
 * limited: receiving is never refused.
 *
 * This class only holds the numbers. The check itself is in
 * {@code PaymentService}, under the sender's row lock, which is what makes
 * it hold under concurrent requests.
 */
@Component
public class SendingLimits {

    private final long dailySendCents;
    private final int paymentsPerMinute;

    public SendingLimits(
            @Value("${ledger.limits.daily-send-cents}") long dailySendCents,
            @Value("${ledger.limits.payments-per-minute}") int paymentsPerMinute) {
        if (dailySendCents <= 0 || paymentsPerMinute <= 0) {
            throw new IllegalStateException("ledger.limits.daily-send-cents and ledger.limits.payments-per-minute "
                    + "must be positive (got " + dailySendCents + " and " + paymentsPerMinute + ")");
        }
        this.dailySendCents = dailySendCents;
        this.paymentsPerMinute = paymentsPerMinute;
    }

    /** The service-wide daily limit in cents: the default, and the most an account may have. */
    public long serviceDailySendCents() {
        return dailySendCents;
    }

    /** The service-wide velocity limit: the default, and the most an account may have. */
    public int servicePaymentsPerMinute() {
        return paymentsPerMinute;
    }

    /** The daily limit that applies to this account. */
    public long dailyFor(Account account) {
        return account.dailySendLimit() == null ? dailySendCents : Math.min(account.dailySendLimit(), dailySendCents);
    }

    /** The velocity limit that applies to this account. */
    public int perMinuteFor(Account account) {
        return account.paymentsPerMinute() == null
                ? paymentsPerMinute
                : Math.min(account.paymentsPerMinute(), paymentsPerMinute);
    }

    /**
     * Checks limits asked for when an account is opened: each may be absent
     * (use the service's) or at most the service's. Raising a limit above
     * the service's is not something a client can do for itself.
     */
    public void checkRequested(Long dailySendLimit, Integer requestedPerMinute) {
        if (dailySendLimit != null && dailySendLimit > dailySendCents) {
            throw new LimitAboveServiceLimitException("dailySendLimit", dailySendCents);
        }
        if (requestedPerMinute != null && requestedPerMinute > paymentsPerMinute) {
            throw new LimitAboveServiceLimitException("paymentsPerMinute", paymentsPerMinute);
        }
    }
}
