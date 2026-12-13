CREATE TABLE studies.notification_outcome (
    environment TEXT NOT NULL,
    command_id UUID NOT NULL REFERENCES studies.notification_command(command_id),
    body JSONB NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (environment, command_id)
);
CREATE TABLE studies.notification_outcome_conflict (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    environment TEXT NOT NULL,
    command_id UUID NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    reason TEXT NOT NULL
);
