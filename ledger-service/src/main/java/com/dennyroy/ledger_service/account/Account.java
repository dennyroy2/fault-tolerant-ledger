package com.dennyroy.ledger_service.account;

import java.time.OffsetDateTime;

/**
 * A row of the {@code accounts} table. Balance is in cents (D9).
 * {@code accountNumberEnc} is the AES-GCM ciphertext of the account number
 * (Step 26, D22), or null if the account has none. Only
 * {@link AccountService} decrypts it.
 */
public record Account(long id, String ownerClient, long balance, OffsetDateTime createdAt, byte[] accountNumberEnc) {
}
