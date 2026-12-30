package com.dennyroy.ledger_service.limits;

import java.time.OffsetDateTime;

/**
 * What one account has sent recently, read under its row lock (Step 30).
 *
 * @param at                 the moment of the check; a payment that passes
 *                           is stored with exactly this {@code created_at}
 * @param sentLastDay        cents sent in (at - 24h, at]
 * @param paymentsLastMinute payments sent in (at - 60s, at]
 * @param oldestInLastMinute when the oldest of those was made, or null if none
 */
public record SendingWindow(OffsetDateTime at, long sentLastDay, long paymentsLastMinute,
        OffsetDateTime oldestInLastMinute) {
}
