-- Allowed milestone state changes. The application checks the same table in code (Transitions.kt)
-- for a clear error, and this trigger refuses anything else, so a bug or a hand-written UPDATE
-- cannot move a milestone along a path the machine does not have. SETTLED has no outgoing edge.
-- DISPUTED can only go to SETTLED, so a dispute freezes release and refund until it is resolved.
CREATE TABLE milestone_transitions (
    from_state  text NOT NULL,
    to_state    text NOT NULL,
    PRIMARY KEY (from_state, to_state)
);

INSERT INTO milestone_transitions (from_state, to_state) VALUES
    ('PENDING', 'FUNDED'),
    ('FUNDED', 'PART_SETTLED'),
    ('FUNDED', 'SETTLED'),
    ('FUNDED', 'DISPUTED'),
    ('PART_SETTLED', 'PART_SETTLED'),
    ('PART_SETTLED', 'SETTLED'),
    ('PART_SETTLED', 'DISPUTED'),
    ('DISPUTED', 'SETTLED');

CREATE FUNCTION guard_milestone_transition() RETURNS trigger AS $$
BEGIN
    IF NEW.released_amount < OLD.released_amount OR NEW.refunded_amount < OLD.refunded_amount THEN
        RAISE EXCEPTION 'milestone % amounts cannot go down', OLD.id USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM milestone_transitions WHERE from_state = OLD.state AND to_state = NEW.state
    ) THEN
        RAISE EXCEPTION 'illegal milestone transition % -> % for %', OLD.state, NEW.state, OLD.id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER milestones_transition_guard
    BEFORE UPDATE ON milestones
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state
          OR OLD.released_amount IS DISTINCT FROM NEW.released_amount
          OR OLD.refunded_amount IS DISTINCT FROM NEW.refunded_amount)
    EXECUTE FUNCTION guard_milestone_transition();
