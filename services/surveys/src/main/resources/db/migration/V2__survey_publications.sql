CREATE TABLE surveys.publication (
    questionnaire_id uuid PRIMARY KEY REFERENCES surveys.questionnaire(id),
    version bigint NOT NULL CHECK (version > 0),
    content jsonb NOT NULL,
    token_digest bytea NOT NULL UNIQUE CHECK (octet_length(token_digest) = 32),
    notice_version text NOT NULL CHECK (btrim(notice_version) <> ''),
    opens_at timestamptz NOT NULL,
    closes_at timestamptz NOT NULL,
    stopped_at timestamptz,
    stop_reason text CHECK (stop_reason IN ('CLOSED', 'REVOKED')),
    rate_minute timestamptz,
    rate_attempts integer NOT NULL DEFAULT 0 CHECK (rate_attempts >= 0),
    CHECK (opens_at < closes_at),
    CHECK ((stopped_at IS NULL) = (stop_reason IS NULL)),
    UNIQUE (questionnaire_id, version, notice_version)
);

CREATE TABLE surveys.response (
    receipt_id uuid PRIMARY KEY,
    questionnaire_id uuid NOT NULL,
    version bigint NOT NULL,
    notice_version text NOT NULL,
    request_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal BETWEEN 1 AND 500),
    submission jsonb NOT NULL CHECK (jsonb_typeof(submission) = 'object'
        AND submission @> '{"accepted": true}'::jsonb),
    FOREIGN KEY (questionnaire_id, version, notice_version)
        REFERENCES surveys.publication(questionnaire_id, version, notice_version),
    UNIQUE (questionnaire_id, request_id),
    UNIQUE (questionnaire_id, ordinal)
);
