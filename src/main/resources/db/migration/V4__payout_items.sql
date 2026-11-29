-- Money that has left escrow for a party but not yet been paid out to their bank. The settlement
-- sweep turns PENDING rows into PAID, in batches. A PAID row must point at the ledger entry that
-- paid it, so a payout cannot be marked paid without moving the money.
CREATE TABLE payout_items (
    id                bigserial PRIMARY KEY,
    party_id          uuid NOT NULL REFERENCES parties (id),
    escrow_id         uuid NOT NULL REFERENCES escrows (id),
    milestone_id      uuid NOT NULL REFERENCES milestones (id),
    amount            bigint NOT NULL CHECK (amount > 0),
    reason            text NOT NULL CHECK (reason IN ('RELEASE', 'FEE', 'REFUND', 'RESOLUTION')),
    status            text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PAID')),
    source_entry_id   bigint NOT NULL REFERENCES journal_entries (id),
    settled_entry_id  bigint REFERENCES journal_entries (id),
    created_at        timestamptz NOT NULL DEFAULT now(),
    paid_at           timestamptz,
    CHECK ((status = 'PAID') = (settled_entry_id IS NOT NULL AND paid_at IS NOT NULL))
);

CREATE INDEX payout_items_pending_idx ON payout_items (id) WHERE status = 'PENDING';
CREATE INDEX payout_items_party_idx ON payout_items (party_id);
