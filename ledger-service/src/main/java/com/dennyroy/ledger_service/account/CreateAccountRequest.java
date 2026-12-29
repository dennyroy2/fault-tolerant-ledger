package com.dennyroy.ledger_service.account;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** Body of {@code POST /accounts}. {@code openingBalance} is in cents. */
public record CreateAccountRequest(
        @NotBlank @Size(max = 100) String ownerClient,
        @NotNull @PositiveOrZero Long openingBalance) {
}
