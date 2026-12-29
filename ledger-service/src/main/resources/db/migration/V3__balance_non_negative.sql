-- Step 18: safety net for invariant 5 (no overdrafts).
--
-- The payment code already checks funds while holding a row lock on the
-- sender, so this should never fire. If a future bug ever skips that check,
-- the database refuses the write and the whole payment rolls back, instead of
-- silently committing a negative balance.
ALTER TABLE accounts
    ADD CONSTRAINT accounts_balance_non_negative CHECK (balance >= 0);
