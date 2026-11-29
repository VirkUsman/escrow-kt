-- A dispute freezes a milestone (state DISPUTED) until it is resolved. At most one open dispute
-- per milestone, enforced by a partial unique index, and a resolved dispute records how the
-- remaining funds were split.
CREATE TABLE disputes (
    id            uuid PRIMARY KEY,
    milestone_id  uuid NOT NULL REFERENCES milestones (id),
    opened_by     uuid NOT NULL REFERENCES parties (id),
    reason        text NOT NULL CHECK (length(btrim(reason)) > 0),
    status        text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    to_seller     bigint CHECK (to_seller >= 0),
    to_buyer      bigint CHECK (to_buyer >= 0),
    opened_at     timestamptz NOT NULL DEFAULT now(),
    resolved_at   timestamptz,
    CHECK ((status = 'RESOLVED') = (to_seller IS NOT NULL AND to_buyer IS NOT NULL AND resolved_at IS NOT NULL))
);

CREATE UNIQUE INDEX disputes_one_open_per_milestone ON disputes (milestone_id) WHERE status = 'OPEN';
