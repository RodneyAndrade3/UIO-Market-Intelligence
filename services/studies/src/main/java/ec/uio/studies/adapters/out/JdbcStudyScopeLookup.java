package ec.uio.studies.adapters.out;

import ec.uio.studies.application.StudyScopeLookup;
import ec.uio.studies.domain.StudyLocation;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcStudyScopeLookup implements StudyScopeLookup {
    private final JdbcClient jdbc;

    JdbcStudyScopeLookup(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<StudyScope> find(UUID studyId, UUID ownerId) {
        return jdbc.sql("""
                SELECT id, owner_account_id, state, study_version, control_epoch, geographic_reference,
                       geographic_version, synthetic, center_latitude, center_longitude, radius_m
                FROM studies.study WHERE id = :study AND owner_account_id = :owner
                """)
                .param("study", studyId).param("owner", ownerId)
                .query((row, index) -> new StudyScope(row.getObject("id", UUID.class),
                        row.getObject("owner_account_id", UUID.class), row.getString("state"),
                        row.getLong("study_version"), row.getLong("control_epoch"),
                        row.getString("geographic_reference"), row.getInt("geographic_version"),
                        row.getBoolean("synthetic"), row.getObject("radius_m") == null ? null :
                        new StudyLocation(row.getDouble("center_latitude"), row.getDouble("center_longitude"),
                                row.getInt("radius_m")))).optional();
    }
}
