package ec.uio.studies.adapters.out;

import ec.uio.studies.application.ScopeCatalog;
import ec.uio.studies.application.StudyStore;
import ec.uio.studies.domain.DraftStudy;
import ec.uio.studies.domain.StudyCommand;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class JdbcStudyStore implements StudyStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String environment;
    private final JsonMapper json = new JsonMapper();
    public JdbcStudyStore(JdbcTemplate jdbc, TransactionTemplate transaction,
                          @Value("${uio.environment:local}") String environment) {
        this.jdbc = jdbc; this.transaction = transaction; this.environment = environment;
    }
    @Override public java.util.List<DraftStudy> list(UUID owner, int offset) {
        return jdbc.query("""
                SELECT * FROM studies.study WHERE owner_account_id = ?
                ORDER BY created_at DESC, id DESC LIMIT 51 OFFSET ?
                """, (rs, row) -> new DraftStudy(rs.getObject("id", UUID.class), owner, rs.getString("state"),
                rs.getString("business_idea"), rs.getString("objective"), rs.getString("geographic_reference"),
                rs.getInt("geographic_version"), rs.getString("coverage"), rs.getString("geographic_status"),
                rs.getBoolean("synthetic"), rs.getString("proposed_audience"), rs.getString("audience_status"),
                rs.getTimestamp("created_at").toInstant()), owner, offset);
    }

    @Override public Result create(StudyCommand command, ScopeCatalog.Scope scope) {
        // Hash only the versioned business input; identity/key scope the receipt, correlation may change.
        var input = new Input(command.businessIdea(), command.objective(),
                command.geographicReference(), command.geographicVersion(), command.proposedAudience());
        var location = command.location();
        // Keep the original v1 serialization byte-for-byte for existing receipts.
        String hash = hash(json.writeValueAsString(location == null ? input : java.util.List.of(input, location)));
        return transaction.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            // Database-scoped serialization across processes; hash collisions only serialize unrelated keys.
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                    command.owner() + ":CreateStudy:v1:" + command.key());
            var receipts = jdbc.queryForList("""
                    SELECT request_hash, response::text FROM studies.idempotency_receipt
                    WHERE owner_account_id = ? AND operation = 'CreateStudy:v1' AND idempotency_key = ?
                    """, command.owner(), command.key());
            if (!receipts.isEmpty()) {
                var receipt = receipts.getFirst();
                if (!hash.equals(receipt.get("request_hash"))) throw new IdempotencyConflict();
                return new Result(json.readValue((String) receipt.get("response"), DraftStudy.class), true);
            }
            var study = new DraftStudy(UUID.randomUUID(), command.owner(), "Draft", command.businessIdea(),
                    command.objective(), scope.reference(), scope.version(), scope.coverage(), scope.status(),
                    scope.synthetic(), command.proposedAudience(), command.proposedAudience().isBlank() ? "UNKNOWN" : "PROPOSED",
                    Instant.now().truncatedTo(ChronoUnit.MICROS));
            jdbc.update("""
                    INSERT INTO studies.study(id,owner_account_id,state,business_idea,objective,geographic_reference,
                    geographic_version,coverage,geographic_status,synthetic,proposed_audience,audience_status,created_at,
                    center_latitude,center_longitude,radius_m)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, study.id(), study.ownerAccountId(), study.state(), study.businessIdea(), study.objective(),
                    study.geographicReference(), study.geographicVersion(), study.coverage(), study.geographicStatus(),
                    study.synthetic(), study.proposedAudience(), study.audienceStatus(), java.sql.Timestamp.from(study.createdAt()),
                    location == null ? null : location.latitude(), location == null ? null : location.longitude(),
                    location == null ? null : location.radiusM());
            jdbc.update("""
                    INSERT INTO studies.idempotency_receipt VALUES (?,'CreateStudy:v1',?,?,?,?::jsonb)
                    """, command.owner(), command.key(), hash, study.id(), json.writeValueAsString(study));
            jdbc.update("""
                    INSERT INTO studies.outbox(event_id,event_type,schema_version,environment,aggregate_id,
                    aggregate_version,correlation_id,occurred_at,payload) VALUES (?,'StudyCreated',1,?,?,1,?,?,?::jsonb)
                    """, UUID.randomUUID(), environment, study.id(), command.correlationId(),
                    java.sql.Timestamp.from(study.createdAt()), json.writeValueAsString(Map.of("study", study)));
            return new Result(study, false);
        });
    }
    private record Input(String businessIdea, String objective, String geographicReference,
                         int geographicVersion, String proposedAudience) {}
    private static String hash(String input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
}
