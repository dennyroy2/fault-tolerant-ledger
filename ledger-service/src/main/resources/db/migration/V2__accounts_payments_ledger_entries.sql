-- V1 ledger schema (Phase 1, Step 8).
--
-- Money is stored as BIGINT minor units (cents), never floating point (D9).
-- accounts.balance is a stored balance, updated in the same transaction as the
-- ledger lines (D10). ledger_entries are the history it must always agree with.
--
-- Deliberately NOT here yet (added by later migrations, see roadmap Phase 3):
--   * CHECK (balance >= 0) on accounts: v1 must be able to overdraft so the
--     harness can catch it (invariant 5).
--   * UNIQUE request_id on payments: v1 must be able to double-apply a retried
--     request (invariant 2). Fixed in Step 19.
--   * outbox table: Step 20.

CREATE TABLE accounts (
    id           BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_client TEXT        NOT NULL,
    balance      BIGINT      NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE payments (
    id              BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    request_id      TEXT,                                   -- accepted, not unique in v1
    from_account_id BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id   BIGINT      NOT NULL REFERENCES accounts (id),
    amount          BIGINT      NOT NULL CHECK (amount > 0),
    status          TEXT        NOT NULL CHECK (status IN ('COMPLETED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (from_account_id <> to_account_id)
);

-- One row per side of a money movement. A payment writes two lines:
--   -amount on the sender, +amount on the receiver, summing to zero (invariant 3).
-- An account's opening balance is a single OPENING_BALANCE line with no payment
-- (D11), so "balance = sum of lines" (invariant 4) holds from the first moment.
CREATE TABLE ledger_entries (
    id         BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id BIGINT      NOT NULL REFERENCES accounts (id),
    payment_id BIGINT      REFERENCES payments (id),
    kind       TEXT        NOT NULL CHECK (kind IN ('OPENING_BALANCE', 'PAYMENT')),
    amount     BIGINT      NOT NULL,                        -- signed cents
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((kind = 'PAYMENT') = (payment_id IS NOT NULL))
);

CREATE INDEX ledger_entries_account_id_idx ON ledger_entries (account_id, id);
CREATE INDEX ledger_entries_payment_id_idx ON ledger_entries (payment_id);
