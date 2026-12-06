create schema evidence;

create table evidence.source_version (
    study_id uuid not null,
    source_id uuid not null,
    version integer not null check (version > 0),
    document jsonb not null,
    primary key (study_id, source_id, version)
);

create table evidence.import_batch (
    study_id uuid not null,
    id uuid not null,
    source_id uuid not null,
    source_version integer not null,
    digest text not null,
    document jsonb not null,
    primary key (study_id, id),
    foreign key (study_id, source_id, source_version)
        references evidence.source_version (study_id, source_id, version)
);

create table evidence.revision (
    study_id uuid not null,
    id uuid not null,
    version integer not null check (version > 0),
    source_id uuid not null,
    source_version integer not null,
    batch_id uuid,
    document jsonb not null,
    primary key (study_id, id, version),
    foreign key (study_id, source_id, source_version)
        references evidence.source_version (study_id, source_id, version),
    foreign key (study_id, batch_id) references evidence.import_batch (study_id, id)
);

create table evidence.current_key (
    study_id uuid not null,
    id uuid not null,
    version integer not null,
    type text not null,
    fingerprint text,
    primary key (study_id, id),
    unique (study_id, type, fingerprint),
    foreign key (study_id, id, version) references evidence.revision (study_id, id, version)
);

create table evidence.publication (
    command_id uuid primary key,
    study_id uuid not null,
    target_id uuid not null,
    request jsonb not null,
    receipt jsonb,
    unique (study_id, command_id),
    unique (study_id, target_id)
);

create table evidence.publication_item (
    study_id uuid not null,
    evidence_id uuid not null,
    version integer not null,
    command_id uuid not null,
    primary key (study_id, evidence_id, version),
    foreign key (study_id, evidence_id, version) references evidence.revision (study_id, id, version),
    foreign key (study_id, command_id) references evidence.publication (study_id, command_id)
);
