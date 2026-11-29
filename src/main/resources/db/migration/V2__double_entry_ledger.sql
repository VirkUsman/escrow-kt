-- Every money movement is one journal entry made of signed lines in integer minor units.
-- The sum of an entry's lines must be zero (debits equal credits). The check runs as a deferred
-- constraint trigger, so it is judged at COMMIT on the complete entry, and a transaction that
-- leaves an entry unbalanced cannot commit.
CREATE TABLE journal_entries (
    id            bigserial PRIMARY KEY,
    kind          text NOT NULL,
    escrow_id     uuid REFERENCES escrows (id),
    milestone_id  uuid REFERENCES milestones (id),
    memo          text,
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ledger_lines (
    id        bigserial PRIMARY KEY,
    entry_id  bigint NOT NULL REFERENCES journal_entries (id),
    account   text NOT NULL CHECK (length(account) > 0),
    amount    bigint NOT NULL CHECK (amount <> 0)
);

CREATE INDEX ledger_lines_entry_idx ON ledger_lines (entry_id);
CREATE INDEX ledger_lines_account_idx ON ledger_lines (account);
CREATE INDEX journal_entries_milestone_idx ON journal_entries (milestone_id);

CREATE FUNCTION assert_entry_balanced() RETURNS trigger AS $$
DECLARE
    eid bigint;
    total bigint;
    n integer;
BEGIN
    IF TG_TABLE_NAME = 'journal_entries' THEN
        eid := NEW.id;
    ELSE
        eid := NEW.entry_id;
    END IF;
    SELECT coalesce(sum(amount), 0), count(*) INTO total, n FROM ledger_lines WHERE entry_id = eid;
    IF n < 2 THEN
        RAISE EXCEPTION 'journal entry % has % lines, need at least 2', eid, n USING ERRCODE = '23514';
    END IF;
    IF total <> 0 THEN
        RAISE EXCEPTION 'journal entry % is unbalanced by %', eid, total USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER ledger_lines_balanced
    AFTER INSERT ON ledger_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

CREATE CONSTRAINT TRIGGER journal_entries_balanced
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

-- The ledger is append-only. Corrections are new entries.
CREATE FUNCTION refuse_ledger_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'the ledger is append-only (% on %)', TG_OP, TG_TABLE_NAME USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION refuse_ledger_change();
CREATE TRIGGER ledger_lines_append_only BEFORE UPDATE OR DELETE ON ledger_lines
    FOR EACH ROW EXECUTE FUNCTION refuse_ledger_change();
