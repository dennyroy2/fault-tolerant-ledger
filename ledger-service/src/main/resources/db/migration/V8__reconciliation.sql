-- Step 29: the reconciliation job's record of every run and every mismatch
-- it found (D25). Written by the job only; nothing here affects money.

CREATE TABLE reconciliation_runs (
    id                    BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    started_at            TIMESTAMPTZ NOT NULL,
    finished_at           TIMESTAMPTZ NOT NULL,
    trigger               TEXT        NOT NULL CHECK (trigger IN ('SCHEDULED', 'MANUAL')),
    status                TEXT        NOT NULL CHECK (status IN ('CLEAN', 'MISMATCHES')),
    accounts_checked      BIGINT      NOT NULL,
    payments_checked      BIGINT      NOT NULL,
    events_checked        BIGINT      NOT NULL,
    audit_entries_checked BIGINT      NOT NULL,
    mismatch_count        BIGINT      NOT NULL,   -- all found; at most 1,000 per check are stored below
    CHECK ((status = 'CLEAN') = (mismatch_count = 0))
);

CREATE TABLE reconciliation_mismatches (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id     BIGINT NOT NULL REFERENCES reconciliation_runs (id),
    check_name TEXT   NOT NULL,     -- e.g. BALANCE_MISMATCH, MISSING_EVENT
    subject    TEXT   NOT NULL,     -- e.g. account:11, payment:42, ledger
    detail     TEXT   NOT NULL
);

CREATE INDEX reconciliation_mismatches_run_idx ON reconciliation_mismatches (run_id);

-- The "every account and payment has an audit entry" check looks entries up
-- by subject.
CREATE INDEX audit_log_subject_idx ON audit_log (subject);
