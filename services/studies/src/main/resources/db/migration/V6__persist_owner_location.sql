-- Keep exact coordinates private to the study. No address or point in events or receipts.
ALTER TABLE studies.study
    ADD COLUMN center_latitude DOUBLE PRECISION,
    ADD COLUMN center_longitude DOUBLE PRECISION,
    ADD COLUMN radius_m INTEGER,
    ADD CONSTRAINT study_location_consistent CHECK (
        (geographic_reference <> 'owner:quito' AND center_latitude IS NULL
         AND center_longitude IS NULL AND radius_m IS NULL)
        OR (geographic_reference = 'owner:quito' AND geographic_version = 1
            AND NOT synthetic AND geographic_status = 'OWNER_SELECTED'
            AND center_latitude IS NOT NULL AND center_latitude BETWEEN -0.5 AND 0.1
            AND center_longitude IS NOT NULL AND center_longitude BETWEEN -78.7 AND -78.3
            AND radius_m IS NOT NULL AND radius_m BETWEEN 100 AND 3000)
    );
