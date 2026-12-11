CREATE EXTENSION IF NOT EXISTS postgis;
CREATE SCHEMA geography;

CREATE TABLE geography.owner_write_lock (
    owner_id UUID PRIMARY KEY
);

CREATE TABLE geography.operation_receipt (
    owner_id UUID NOT NULL,
    study_id UUID NOT NULL,
    operation TEXT NOT NULL CHECK (operation IN ('discover', 'manual', 'review', 'publish')),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    response JSONB NOT NULL,
    PRIMARY KEY (owner_id, study_id, operation, idempotency_key)
);

CREATE UNIQUE INDEX publication_command_unique
    ON geography.operation_receipt (idempotency_key) WHERE operation = 'publish';

CREATE TABLE geography.discovery (
    study_id UUID NOT NULL,
    id UUID NOT NULL,
    owner_id UUID NOT NULL,
    retrieved_at TIMESTAMPTZ NOT NULL,
    result JSONB NOT NULL,
    PRIMARY KEY (study_id, id)
);

CREATE INDEX discovery_owner_quota ON geography.discovery (owner_id, retrieved_at);
CREATE INDEX discovery_study_quota ON geography.discovery (owner_id, study_id, retrieved_at);

CREATE TABLE geography.establishment_revision (
    study_id UUID NOT NULL,
    id UUID NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    position geography(Point, 4326),
    record JSONB NOT NULL,
    PRIMARY KEY (study_id, id, version)
);

CREATE TABLE geography.publication_item (
    study_id UUID NOT NULL,
    evidence_id UUID NOT NULL,
    evidence_version BIGINT NOT NULL CHECK (evidence_version > 0),
    establishment_id UUID NOT NULL,
    item JSONB NOT NULL,
    PRIMARY KEY (study_id, evidence_id, evidence_version)
);
