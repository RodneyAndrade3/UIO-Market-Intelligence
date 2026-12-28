CREATE TABLE ms10_head (
    stream text PRIMARY KEY CHECK (stream IN ('AUDIT', 'SUPPRESSION')),
    journal_id uuid NOT NULL UNIQUE,
    revision bigint NOT NULL CHECK (revision >= 0),
    tag bytea NOT NULL CHECK (octet_length(tag) = 32)
);
CREATE TABLE ms10_entry (
    stream text NOT NULL REFERENCES ms10_head(stream),
    revision bigint NOT NULL CHECK (revision > 0),
    payload bytea NOT NULL CHECK (octet_length(payload) <= 16384),
    tag bytea NOT NULL CHECK (octet_length(tag) = 32),
    PRIMARY KEY (stream, revision)
);
CREATE FUNCTION ms10_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'journal is append only';
END
$$;
CREATE TRIGGER ms10_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON ms10_entry
FOR EACH STATEMENT EXECUTE FUNCTION ms10_immutable();
