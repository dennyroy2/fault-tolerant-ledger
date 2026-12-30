package com.dennyroy.ledger_service.account;

import com.dennyroy.ledger_service.web.Limits;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Body of {@code POST /accounts}. {@code openingBalance} is in cents.
 *
 * There's no owner field: since Step 25 the account belongs to the client
 * whose access token opened it. (An {@code ownerClient} in the body, which
 * the API took before, is ignored.)
 *
 * {@code accountNumber} is optional (Step 26): 8 to 34 upper-case letters
 * and digits, which covers plain bank account numbers and IBANs written
 * without spaces. It's encrypted before it's stored (D22).
 *
 * {@code dailySendLimit} (cents per rolling 24 hours) and
 * {@code paymentsPerMinute} are optional (Step 30, D26): the account's own
 * sending limits. Each may only be lower than the service's; left out, the
 * service limit applies.
 */
public record CreateAccountRequest(
        @NotNull @PositiveOrZero
        @Max(value = Limits.MAX_OPENING_BALANCE_CENTS,
                message = "must be at most " + Limits.MAX_OPENING_BALANCE_CENTS + " cents")
        Long openingBalance,
        @Pattern(regexp = "[A-Z0-9]{8,34}", message = "must be 8 to 34 upper-case letters or digits")
        String accountNumber,
        @Positive Long dailySendLimit,
        @Positive Integer paymentsPerMinute) {
}
