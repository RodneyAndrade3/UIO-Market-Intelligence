CREATE SCHEMA reports;
CREATE TABLE reports.study_guard (
    study_id UUID PRIMARY KEY,
    latest_cut JSONB NOT NULL
);
CREATE TABLE reports.snapshot (
    snapshot_id UUID PRIMARY KEY,
    study_id UUID NOT NULL REFERENCES reports.study_guard,
    snapshot JSONB NOT NULL,
    UNIQUE (study_id, snapshot_id)
);
CREATE TABLE reports.revision (
    report_id UUID NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    revision_id UUID UNIQUE NOT NULL,
    study_id UUID NOT NULL,
    snapshot_id UUID NOT NULL,
    draft JSONB NOT NULL,
    created_order BIGINT GENERATED ALWAYS AS IDENTITY,
    PRIMARY KEY (report_id, version),
    FOREIGN KEY (study_id, snapshot_id) REFERENCES reports.snapshot (study_id, snapshot_id)
);
CREATE INDEX latest_report_by_cut ON reports.revision (study_id, snapshot_id, created_order DESC)
    WHERE version = 1;
CREATE TABLE reports.approval (
    revision_id UUID PRIMARY KEY REFERENCES reports.revision (revision_id),
    approval JSONB NOT NULL
);
