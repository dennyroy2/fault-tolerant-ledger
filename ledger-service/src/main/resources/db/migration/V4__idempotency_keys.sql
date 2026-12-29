-- Step 19: idempotency keys (D16).
--
-- One row per (client, request id): the first request with a key claims it,
-- and every later request with the same key gets the stored result instead of
-- moving money again. The row is written in the SAME transaction as the
-- payment, so the two are committed together or not at all: a crash before
-- commit frees the key (the retry runs for real), and a crash after commit
-- keeps it (the retry is answered from here).
--
-- The primary key is what makes two identical requests arriving at the same
-- instant safe: the second INSERT waits on the first's uncommitted row in the
-- unique index, then sees it once the first commits.
CREATE TABLE idempotency_keys (
    client_id         TEXT        NOT NULL,
    request_id        TEXT        NOT NULL,
    -- What the key was first used for. Reusing the key for a different
    -- payment is rejected instead of silently returning the old result.
    from_account_id   BIGINT      NOT NULL,
    to_account_id     BIGINT      NOT NULL,
    amount            BIGINT      NOT NULL,
    -- The stored result. NULL only inside the transaction that claimed the
    -- key, before it records what happened; never NULL once committed.
    outcome           TEXT        CHECK (outcome IN ('COMPLETED', 'INSUFFICIENT_FUNDS')),
    payment_id        BIGINT      UNIQUE REFERENCES payments (id),
    available_balance BIGINT,     -- for INSUFFICIENT_FUNDS: the balance we saw
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, request_id),
    CHECK ((outcome = 'COMPLETED') = (payment_id IS NOT NULL)),
    CHECK ((outcome = 'INSUFFICIENT_FUNDS') = (available_balance IS NOT NULL))
);
