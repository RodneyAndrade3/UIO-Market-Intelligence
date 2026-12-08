package db.migration;

import ec.uio.evidence.domain.Records.Evidence;
import java.sql.SQLException;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import tools.jackson.databind.json.JsonMapper;

public final class V3__Refresh_commercial_fingerprints extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws SQLException {
        var json = JsonMapper.builder().build();
        var connection = context.getConnection();
        try (var select = connection.prepareStatement("""
                select r.study_id, r.id, r.document from evidence.current_key k
                join evidence.revision r using (study_id, id, version)
                where k.type in ('PRICE', 'SUPPLIER') and k.fingerprint is not null
                """);
             var update = connection.prepareStatement("""
                update evidence.current_key set fingerprint = ? where study_id = ? and id = ?
                """)) {
            select.setFetchSize(100);
            try (var rows = select.executeQuery()) {
                while (rows.next()) {
                    Evidence evidence = json.readValue(rows.getString("document"), Evidence.class);
                    update.setString(1, evidence.value().fingerprint(evidence.observedOn()));
                    update.setObject(2, rows.getObject("study_id"));
                    update.setObject(3, rows.getObject("id"));
                    update.executeUpdate();
                }
            }
        }
    }
}
