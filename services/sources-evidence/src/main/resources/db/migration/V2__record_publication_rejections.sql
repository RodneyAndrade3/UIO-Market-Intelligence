alter table evidence.publication
    add column rejection jsonb,
    add constraint publication_single_outcome check (receipt is null or rejection is null),
    drop constraint publication_study_id_target_id_key;

create unique index publication_active_target
    on evidence.publication (study_id, target_id) where rejection is null;

alter table evidence.publication_item
    drop constraint publication_item_pkey,
    add primary key (study_id, evidence_id, version, command_id);

create index publication_item_command on evidence.publication_item (study_id, command_id);
