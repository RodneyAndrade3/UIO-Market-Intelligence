CREATE TABLE accounts.account (
    id UUID PRIMARY KEY,
    active BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Provision only after confirming a provider invitation and verified email.
-- Neither email addresses nor user-editable JWT metadata identify an account.
CREATE TABLE accounts.external_identity (
    issuer TEXT NOT NULL CHECK (length(trim(issuer)) > 0),
    subject UUID NOT NULL,
    account_id UUID NOT NULL REFERENCES accounts.account(id),
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (issuer, subject),
    UNIQUE (account_id, issuer)
);

CREATE TABLE accounts.account_role (
    account_id UUID NOT NULL REFERENCES accounts.account(id),
    role TEXT NOT NULL CHECK (role IN ('STUDY_OWNER', 'ADMIN', 'OPERATOR')),
    PRIMARY KEY (account_id, role)
);
