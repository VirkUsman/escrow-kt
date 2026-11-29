-- One row per Idempotency-Key. It is inserted in the same transaction as the work it guards, so
-- either both are committed or neither is. request_hash covers method, path and body: the same
-- key with anything different is refused instead of replayed.
CREATE TABLE idempotency_keys (
    key              text PRIMARY KEY CHECK (length(key) BETWEEN 1 AND 200),
    request_hash     text NOT NULL,
    response_status  integer,
    response_body    text,
    created_at       timestamptz NOT NULL DEFAULT now()
);
