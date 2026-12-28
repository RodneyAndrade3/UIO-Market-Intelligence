CREATE SCHEMA analysis;

CREATE TABLE analysis.study_lock (
    study_id UUID PRIMARY KEY,
    owner_id UUID NOT NULL,
    UNIQUE(study_id, owner_id)
);

-- Every change receives a new row. Never overwrite the cut behind a reviewed snapshot.
CREATE TABLE analysis.plan (
    study_id UUID NOT NULL,
    owner_id UUID NOT NULL,
    study_version BIGINT NOT NULL CHECK (study_version > 0),
    evidence_version BIGINT NOT NULL CHECK (evidence_version >= 0),
    revision BIGINT NOT NULL CHECK (revision > 0),
    snapshot_id UUID NOT NULL UNIQUE,
    cutoff TIMESTAMPTZ NOT NULL,
    body JSONB NOT NULL,
    PRIMARY KEY(study_id, study_version, evidence_version, revision),
    FOREIGN KEY(study_id, owner_id) REFERENCES analysis.study_lock(study_id, owner_id)
);
