-- A provider's automatic email linking must not inherit an application's approval.
-- Review the exact Supabase auth.identities.id/provider pairs through a trusted
-- administrative channel. Never seed this table by matching email addresses.
CREATE TABLE accounts.approved_provider_identity (
    issuer TEXT NOT NULL,
    subject UUID NOT NULL,
    provider TEXT NOT NULL CHECK (provider IN ('email', 'google', 'azure')),
    identity_id UUID NOT NULL,
    PRIMARY KEY (issuer, subject, provider, identity_id),
    UNIQUE (issuer, provider, identity_id),
    FOREIGN KEY (issuer, subject) REFERENCES accounts.external_identity(issuer, subject)
);
