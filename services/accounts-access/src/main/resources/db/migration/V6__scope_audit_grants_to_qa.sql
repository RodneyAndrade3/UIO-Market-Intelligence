-- Existing LOCAL grants and revocations remain local. No QA access is granted by migration.
ALTER TABLE accounts.audit_read_grant
    DROP CONSTRAINT audit_read_grant_environment_check,
    ADD CONSTRAINT audit_read_grant_environment_check CHECK (environment IN ('LOCAL', 'QA'));
