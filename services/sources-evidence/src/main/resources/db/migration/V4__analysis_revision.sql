-- Latest authorized membership only, serialized under the existing per-study lock.
create table evidence.analysis_revision (
    study_id uuid primary key,
    version bigint not null check (version between 0 and 9007199254740991),
    members jsonb not null
);
