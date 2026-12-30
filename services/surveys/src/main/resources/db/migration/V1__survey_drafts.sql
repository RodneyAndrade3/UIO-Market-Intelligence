CREATE SCHEMA IF NOT EXISTS surveys;

CREATE TABLE surveys.questionnaire (
    id uuid PRIMARY KEY,
    study_id uuid NOT NULL,
    owner_account_id uuid NOT NULL,
    slot smallint NOT NULL CHECK (slot BETWEEN 1 AND 5),
    version bigint NOT NULL CHECK (version > 0),
    content jsonb NOT NULL CHECK (
        jsonb_typeof(content) = 'object' AND content ? 'questions'
        AND jsonb_typeof(content->'questions') = 'array'
        AND jsonb_array_length(content->'questions') <= 20
    ),
    approved_by uuid,
    approved_at timestamptz,
    UNIQUE (study_id, slot),
    CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    CHECK (approved_by IS NULL OR (
        approved_by = owner_account_id AND jsonb_array_length(content->'questions') > 0
        AND content ? 'recruitment' AND jsonb_typeof(content->'recruitment') = 'object'
    ))
);
