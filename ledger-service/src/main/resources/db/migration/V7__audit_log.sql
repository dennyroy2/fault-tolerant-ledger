-- Step 27: a tamper-evident, append-only audit log (D23).
--
-- One row per state change (account opened, payment completed), written in
-- the same transaction as the change itself. Each row stores
--   hash = HMAC-SHA256(audit key, seq | occurred_at | actor | action | subject | details | prev_hash)
-- and prev_hash = the previous row's hash (32 zero bytes for seq 1). Editing,
-- deleting or reordering any row breaks the chain at that row, and the
-- verifier (GET /audit/verification) names it.
--
-- seq is assigned by the application, one more than the current head, while
-- holding a transaction-level lock, so the chain has no gaps and no forks.
-- details is TEXT, not JSONB: JSONB would normalise the bytes and the hash
-- covers the exact text.

CREATE TABLE audit_log (
    seq         BIGINT      PRIMARY KEY CHECK (seq > 0),
    occurred_at TIMESTAMPTZ NOT NULL,
    actor       TEXT        NOT NULL,     -- the OAuth2 client (token azp, D20)
    action      TEXT        NOT NULL,     -- ACCOUNT_OPENED, PAYMENT_COMPLETED
    subject     TEXT        NOT NULL,     -- e.g. account:11, payment:42
    details     TEXT        NOT NULL,
    prev_hash   BYTEA       NOT NULL CHECK (octet_length(prev_hash) = 32),
    hash        BYTEA       NOT NULL CHECK (octet_length(hash) = 32)
);

-- Append-only, first layer: the application's own connection can't change
-- or remove a row. (The table owner can still disable this trigger, which is
-- exactly the attacker the hash chain is for: what they change, it shows.)
CREATE FUNCTION audit_log_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_log is append-only: % is not allowed', TG_OP;
END;
$$;

CREATE TRIGGER audit_log_no_update_or_delete
    BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION audit_log_append_only();

CREATE TRIGGER audit_log_no_truncate
    BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION audit_log_append_only();
