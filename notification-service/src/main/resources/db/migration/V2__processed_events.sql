-- Step 21: idempotent consumer (D18).
--
-- Kafka delivers at least once, and since Step 20 the ledger's outbox relay
-- can publish an event more than once. Each event has a fixed event_id, so
-- the consumer records every event id it has handled, in the SAME transaction
-- as the notification it wrote. A repeat finds its id here and is skipped.
--
--   crash before commit -> neither row exists -> redelivery is handled for real
--   crash after commit  -> both rows exist    -> redelivery is skipped
CREATE TABLE processed_events (
    event_id     UUID        PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Events handled before this migration already have notifications; mark them
-- processed so a replay of the topic doesn't notify them again.
INSERT INTO processed_events (event_id, processed_at)
SELECT event_id, min(sent_at) FROM notifications GROUP BY event_id;
