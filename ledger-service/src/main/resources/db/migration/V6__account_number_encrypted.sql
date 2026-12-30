-- Step 26: an account number, encrypted before it reaches the database.
--
-- The ledger encrypts the number with AES-256-GCM (FieldEncryptor, D22) and
-- stores only the result here:
--   1 byte key version | 12-byte random nonce | ciphertext | 16-byte auth tag
-- The plaintext never appears in this table, in its indexes, or in the WAL.
-- Anyone with the database but not LEDGER_ENCRYPTION_KEY sees random bytes.
--
-- Nullable: accounts opened without a number (and every account opened
-- before this migration) have none.

ALTER TABLE accounts ADD COLUMN account_number_enc BYTEA;
