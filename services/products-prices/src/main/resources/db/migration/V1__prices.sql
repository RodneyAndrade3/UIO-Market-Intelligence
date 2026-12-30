CREATE SCHEMA prices;

CREATE TABLE prices.study_lock (
    study_id UUID PRIMARY KEY
);

CREATE TABLE prices.receipt (
    command_id UUID PRIMARY KEY,
    study_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL,
    receipt JSONB NOT NULL,
    UNIQUE (study_id, command_id)
);

CREATE TABLE prices.revision (
    study_id UUID NOT NULL,
    price_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    command_id UUID NOT NULL,
    product_id UUID NOT NULL,
    evidence_id UUID NOT NULL,
    evidence_version BIGINT NOT NULL CHECK (evidence_version > 0),
    observation JSONB NOT NULL,
    PRIMARY KEY (study_id, price_id, revision),
    UNIQUE (study_id, evidence_id, evidence_version),
    FOREIGN KEY (study_id, command_id) REFERENCES prices.receipt (study_id, command_id)
);

CREATE INDEX current_price ON prices.revision (study_id, price_id, revision DESC);
