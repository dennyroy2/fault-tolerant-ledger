package com.dennyroy.ledger_service.account;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Body of {@code POST /accounts}. {@code openingBalance} is in cents.
 *
 * There's no owner field: since Step 25 the account belongs to the client
 * whose access token opened it. (An {@code ownerClient} in the body, which
 * the API took before, is ignored.)
 */
public record CreateAccountRequest(
        @NotNull @PositiveOrZero Long openingBalance) {
}
