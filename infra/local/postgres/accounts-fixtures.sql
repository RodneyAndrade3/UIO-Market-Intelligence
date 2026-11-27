-- LOCAL ONLY: artificial bootstrap data; never an invited account or identity.
CREATE SCHEMA local_fixtures;
CREATE TABLE local_fixtures.bootstrap (
    id uuid PRIMARY KEY,
    label text NOT NULL,
    synthetic boolean NOT NULL CHECK (synthetic)
);
INSERT INTO local_fixtures.bootstrap VALUES
('00000000-0000-4000-8000-000000000001', 'SYNTHETIC accounts bootstrap fixture', true);
