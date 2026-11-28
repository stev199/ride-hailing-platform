-- V12 (P8-5a): rider<->driver chat messages. Forward-fix (D33).
-- seq: per-ride 1..N monotonic (unique(ride_id, seq) is the concurrency backstop -
-- two racing inserts computing the same next seq cannot both land; the loser
-- surfaces chat_seq_conflict and the client retries). The transcript is the
-- persistence the WS gateway (P8-5b) will replay from: after=seq incremental pull.

CREATE TABLE chat_messages (
    id UUID PRIMARY KEY,
    ride_id UUID NOT NULL REFERENCES rides(id),
    sender_id UUID NOT NULL,
    sender_role TEXT NOT NULL CHECK (sender_role IN ('RIDER','DRIVER')),
    seq BIGINT NOT NULL,
    body TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (ride_id, seq)
);

CREATE INDEX idx_chat_messages_ride ON chat_messages (ride_id, seq);
