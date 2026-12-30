CREATE SCHEMA suppliers;

CREATE TABLE suppliers.study_lock (
    study_id uuid PRIMARY KEY
);

CREATE TABLE suppliers.publication (
    study_id uuid NOT NULL,
    command_id uuid NOT NULL,
    request_hash char(64) NOT NULL,
    receipt jsonb NOT NULL,
    PRIMARY KEY (study_id, command_id)
);

CREATE TABLE suppliers.quote_revision (
    study_id uuid NOT NULL,
    evidence_id uuid NOT NULL,
    evidence_version bigint NOT NULL CHECK (evidence_version > 0),
    supplier_id uuid NOT NULL,
    offer jsonb NOT NULL,
    PRIMARY KEY (study_id, evidence_id, evidence_version)
);

CREATE INDEX current_offer ON suppliers.quote_revision (study_id, evidence_id, evidence_version DESC);
