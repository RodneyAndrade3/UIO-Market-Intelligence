-- LOCAL ONLY: artificial bootstrap data; never a real study or survey response.
CREATE SCHEMA local_fixtures;
CREATE TABLE local_fixtures.bootstrap (
    id uuid PRIMARY KEY,
    label text NOT NULL,
    synthetic boolean NOT NULL CHECK (synthetic)
);
INSERT INTO local_fixtures.bootstrap VALUES
('00000000-0000-4000-8000-000000000002', 'SYNTHETIC studies bootstrap fixture', true);
