-- No automatic grants. Provision and revoke through trusted operations only.
create table accounts.audit_read_grant (
    account_id uuid not null references accounts.account(id),
    environment text not null check (environment = 'LOCAL'),
    event_id uuid not null,
    resource_kind text not null check (resource_kind in ('STUDY','EVIDENCE','SURVEY','REPORT','BACKUP')),
    resource_id uuid not null,
    valid_from timestamptz not null,
    valid_until timestamptz not null check (isfinite(valid_until) and valid_until > valid_from),
    revoked_at timestamptz,
    primary key(account_id, environment, event_id)
);
