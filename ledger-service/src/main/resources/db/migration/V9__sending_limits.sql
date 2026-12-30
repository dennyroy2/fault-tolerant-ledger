-- Step 30: per-account sending limits (D26).
--
-- Two business rules on money leaving an account:
--   * a daily limit: the amounts sent in any rolling 24 hours, in cents;
--   * a velocity limit: the number of payments sent in any rolling minute.
--
-- The service has a limit of each kind (ledger.limits.*). An account may set
-- its own, but only a stricter one. NULL means "the service limit applies",
-- so raising or lowering the service limit reaches every such account
-- without touching its row.
ALTER TABLE accounts
    ADD COLUMN daily_send_limit    BIGINT  CHECK (daily_send_limit > 0),
    ADD COLUMN payments_per_minute INTEGER CHECK (payments_per_minute > 0);

-- The limit check reads one sender's payments in the last 24 hours. This
-- index answers it without visiting the table (amount is included).
CREATE INDEX payments_from_account_created_idx
    ON payments (from_account_id, created_at) INCLUDE (amount);
