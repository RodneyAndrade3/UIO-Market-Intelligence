ALTER TABLE studies.study
    ADD COLUMN study_version BIGINT NOT NULL DEFAULT 1 CHECK (study_version > 0),
    ADD COLUMN control_epoch BIGINT NOT NULL DEFAULT 1 CHECK (control_epoch > 0);
