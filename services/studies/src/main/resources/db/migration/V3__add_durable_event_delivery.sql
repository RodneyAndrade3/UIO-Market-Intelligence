ALTER TABLE studies.outbox
    ADD COLUMN delivery_state TEXT NOT NULL DEFAULT 'PENDING',
    ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN lease_token UUID,
    ADD COLUMN last_error TEXT;
UPDATE studies.outbox SET delivery_state = 'DELIVERED' WHERE published_at IS NOT NULL;
ALTER TABLE studies.outbox ADD CONSTRAINT outbox_delivery_state
    CHECK (delivery_state IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'FAILED'));

-- Transport identity preserves poison records as well as valid event envelopes.
CREATE TABLE studies.event_inbox (
    id UUID PRIMARY KEY,
    topic TEXT NOT NULL,
    partition_id INTEGER NOT NULL,
    record_offset BIGINT NOT NULL,
    record_key TEXT,
    body TEXT NOT NULL,
    delivery_state TEXT NOT NULL DEFAULT 'PENDING'
        CHECK (delivery_state IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    lease_token UUID,
    last_error TEXT,
    completed_at TIMESTAMPTZ,
    UNIQUE (topic, partition_id, record_offset)
);
CREATE TABLE studies.event_receipt (
    environment TEXT NOT NULL,
    event_id UUID NOT NULL,
    event_body JSONB NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (environment, event_id)
);
CREATE TABLE studies.notification_command (
    command_id UUID PRIMARY KEY,
    environment TEXT NOT NULL,
    event_id UUID NOT NULL,
    body JSONB NOT NULL,
    delivery_state TEXT NOT NULL DEFAULT 'PENDING'
        CHECK (delivery_state IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    lease_token UUID,
    last_error TEXT,
    dispatched_at TIMESTAMPTZ,
    UNIQUE (environment, event_id),
    FOREIGN KEY (environment, event_id) REFERENCES studies.event_receipt(environment, event_id)
);
CREATE INDEX event_inbox_pending ON studies.event_inbox(next_attempt_at)
    WHERE delivery_state IN ('PENDING', 'IN_FLIGHT');
CREATE INDEX notification_pending ON studies.notification_command(next_attempt_at)
    WHERE delivery_state IN ('PENDING', 'IN_FLIGHT');
