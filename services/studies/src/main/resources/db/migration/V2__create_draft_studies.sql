CREATE TABLE studies.study (
    id UUID PRIMARY KEY,
    owner_account_id UUID NOT NULL,
    state TEXT NOT NULL CHECK (state = 'Draft'),
    business_idea TEXT NOT NULL CHECK (length(business_idea) BETWEEN 1 AND 500),
    objective TEXT NOT NULL CHECK (length(objective) BETWEEN 1 AND 2000),
    geographic_reference TEXT NOT NULL,
    geographic_version INTEGER NOT NULL CHECK (geographic_version > 0),
    coverage TEXT NOT NULL,
    geographic_status TEXT NOT NULL,
    synthetic BOOLEAN NOT NULL,
    proposed_audience TEXT NOT NULL CHECK (length(proposed_audience) <= 1000),
    audience_status TEXT NOT NULL CHECK (audience_status IN ('UNKNOWN', 'PROPOSED')),
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX study_owner_idx ON studies.study(owner_account_id);
CREATE TABLE studies.idempotency_receipt (
    owner_account_id UUID NOT NULL,
    operation TEXT NOT NULL CHECK (operation = 'CreateStudy:v1'),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    study_id UUID NOT NULL REFERENCES studies.study(id),
    response JSONB NOT NULL,
    PRIMARY KEY (owner_account_id, operation, idempotency_key)
);
CREATE TABLE studies.outbox (
    event_id UUID PRIMARY KEY,
    event_type TEXT NOT NULL CHECK (event_type = 'StudyCreated'),
    schema_version INTEGER NOT NULL CHECK (schema_version = 1),
    environment TEXT NOT NULL,
    aggregate_id UUID NOT NULL REFERENCES studies.study(id),
    aggregate_version BIGINT NOT NULL CHECK (aggregate_version = 1),
    correlation_id UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    payload JSONB NOT NULL,
    published_at TIMESTAMPTZ,
    UNIQUE (aggregate_id, event_type, aggregate_version)
);
CREATE INDEX outbox_pending_idx ON studies.outbox(occurred_at) WHERE published_at IS NULL;
