package com.dennyroy.ledger_service.limits;

/**
 * A payment would break one of the sender's limits (Step 30, D26). Mapped to
 * 422 for the daily limit and 429 with Retry-After for the velocity limit.
 */
public class SendingLimitExceededException extends RuntimeException {

    public enum Kind {
        DAILY, VELOCITY
    }

    private final Kind kind;
    private final long limit;
    private final long used;
    private final long retryAfterSeconds;

    private SendingLimitExceededException(Kind kind, String message, long limit, long used, long retryAfterSeconds) {
        super(message);
        this.kind = kind;
        this.limit = limit;
        this.used = used;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static SendingLimitExceededException daily(long accountId, long limit, long sent, long amount) {
        return new SendingLimitExceededException(Kind.DAILY,
                "Account " + accountId + " has sent " + sent + " of its " + limit
                        + " cents in the last 24 hours; a payment of " + amount + " would exceed it",
                limit, sent, 0);
    }

    public static SendingLimitExceededException velocity(long accountId, long limit, long payments,
            long retryAfterSeconds) {
        return new SendingLimitExceededException(Kind.VELOCITY,
                "Account " + accountId + " has made " + payments + " payments in the last minute; its limit is "
                        + limit,
                limit, payments, retryAfterSeconds);
    }

    public Kind kind() {
        return kind;
    }

    public long limit() {
        return limit;
    }

    /** Cents sent in the last 24 hours (daily), or payments in the last minute (velocity). */
    public long used() {
        return used;
    }

    /** Velocity only: seconds until the oldest payment in the window leaves it (at least 1). */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
