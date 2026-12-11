CREATE TABLE accounts.notification_callback_nonce (
    environment TEXT NOT NULL,
    nonce UUID NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (environment, nonce)
);
