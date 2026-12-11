CREATE TABLE IF NOT EXISTS receipt (
    environment TEXT NOT NULL,
    command_id UUID NOT NULL,
    command JSONB NOT NULL,
    execution_id TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'RECEIVED' CHECK (state IN ('RECEIVED', 'NOTIFIED')),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (environment, command_id)
);
CREATE TABLE IF NOT EXISTS execution_attempt (
    environment TEXT NOT NULL,
    command_id UUID NOT NULL,
    execution_id TEXT NOT NULL,
    PRIMARY KEY (environment, command_id, execution_id),
    FOREIGN KEY (environment, command_id) REFERENCES receipt(environment, command_id)
);
CREATE TABLE IF NOT EXISTS quarantine (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    body_hash TEXT NOT NULL,
    reason TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- This is the controlled local destination. Its idempotency key is the receipt key.
CREATE TABLE IF NOT EXISTS notification (
    environment TEXT NOT NULL,
    command_id UUID NOT NULL,
    notification_id UUID NOT NULL UNIQUE,
    message TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (environment, command_id),
    FOREIGN KEY (environment, command_id) REFERENCES receipt(environment, command_id)
);
CREATE TABLE IF NOT EXISTS callback (
    environment TEXT NOT NULL,
    command_id UUID NOT NULL,
    body TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','IN_FLIGHT','DELIVERED','FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    lease_token UUID,
    last_status INTEGER,
    PRIMARY KEY (environment, command_id),
    FOREIGN KEY (environment, command_id) REFERENCES receipt(environment, command_id)
);
