-- One row per notification "sent" (Phase 1, Step 11). Lives in the
-- "notification" schema (D14), owned only by notification-service.
--
-- Deliberately NOT here in v1: UNIQUE (event_id). Kafka delivers at least once,
-- so a redelivered event creates a second notification (invariant 7).
-- Fixed by the idempotent consumer in Step 21.

CREATE TABLE notifications (
    id                   BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id             UUID        NOT NULL,
    payment_id           BIGINT      NOT NULL,
    recipient_account_id BIGINT      NOT NULL,
    amount               BIGINT      NOT NULL,
    message              TEXT        NOT NULL,
    sent_at              TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX notifications_payment_id_idx ON notifications (payment_id);
CREATE INDEX notifications_event_id_idx ON notifications (event_id);
