CREATE TABLE parties (
    id          uuid PRIMARY KEY,
    name        text NOT NULL CHECK (length(btrim(name)) > 0),
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE escrows (
    id            uuid PRIMARY KEY,
    buyer_id      uuid NOT NULL REFERENCES parties (id),
    seller_id     uuid NOT NULL REFERENCES parties (id),
    fee_party_id  uuid REFERENCES parties (id),
    fee_bps       integer NOT NULL DEFAULT 0 CHECK (fee_bps BETWEEN 0 AND 5000),
    currency      char(3) NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CHECK (buyer_id <> seller_id),
    CHECK (fee_party_id IS NULL OR (fee_party_id <> buyer_id AND fee_party_id <> seller_id)),
    CHECK (fee_party_id IS NOT NULL OR fee_bps = 0)
);

-- All amounts are integer minor units (cents). released + refunded can never exceed the milestone
-- amount, whatever the application does.
CREATE TABLE milestones (
    id               uuid PRIMARY KEY,
    escrow_id        uuid NOT NULL REFERENCES escrows (id),
    seq              integer NOT NULL CHECK (seq > 0),
    title            text NOT NULL,
    amount           bigint NOT NULL CHECK (amount > 0),
    released_amount  bigint NOT NULL DEFAULT 0 CHECK (released_amount >= 0),
    refunded_amount  bigint NOT NULL DEFAULT 0 CHECK (refunded_amount >= 0),
    state            text NOT NULL DEFAULT 'PENDING'
                     CHECK (state IN ('PENDING', 'FUNDED', 'PART_SETTLED', 'DISPUTED', 'SETTLED')),
    funded_at        timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now(),
    UNIQUE (escrow_id, seq),
    CHECK (released_amount + refunded_amount <= amount),
    CHECK (state <> 'PENDING' OR (released_amount = 0 AND refunded_amount = 0)),
    CHECK (state <> 'SETTLED' OR released_amount + refunded_amount = amount)
);

CREATE INDEX milestones_escrow_idx ON milestones (escrow_id);
