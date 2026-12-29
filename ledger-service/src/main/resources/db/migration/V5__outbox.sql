-- Step 20: transactional outbox (D17).
--
-- An event is no longer sent to Kafka from the request thread. Instead the
-- payment transaction inserts a row here, so the event is committed together
-- with the payment or not at all. A relay (OutboxRelay) reads unpublished
-- rows, sends them to Kafka, waits for the broker's acknowledgement, and only
-- then sets published_at.
--
-- A crash between commit and publish just leaves the row unpublished, and the
-- relay sends it after restart (fixes F4). A crash after Kafka acknowledged
-- but before published_at was committed sends it again: at-least-once, with
-- the same event_id, which the consumer deduplicates on in Step 21.
CREATE TABLE outbox (
    id           BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     UUID        NOT NULL UNIQUE,
    topic        TEXT        NOT NULL,
    message_key  TEXT        NOT NULL,
    payload      TEXT        NOT NULL,     -- the exact JSON sent; TEXT keeps the bytes as written
    payment_id   BIGINT      NOT NULL REFERENCES payments (id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);

-- The relay's query only ever looks at unpublished rows, oldest first. A
-- partial index stays small however many published rows pile up.
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;
