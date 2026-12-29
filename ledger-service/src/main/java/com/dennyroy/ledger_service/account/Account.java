package com.dennyroy.ledger_service.account;

import java.time.OffsetDateTime;

/** A row of the {@code accounts} table. Balance is in cents (D9). */
public record Account(long id, String ownerClient, long balance, OffsetDateTime createdAt) {
}
