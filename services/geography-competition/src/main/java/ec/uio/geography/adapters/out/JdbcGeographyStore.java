package ec.uio.geography.adapters.out;

import ec.uio.geography.application.GeographyStore;
import ec.uio.geography.application.SpatialQueries;
import ec.uio.geography.domain.Geography.Discovery;
import ec.uio.geography.domain.Geography.Establishment;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Published;
import ec.uio.geography.domain.Geography.Scope;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Rejection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Repository
class JdbcGeographyStore implements GeographyStore, SpatialQueries {
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    JdbcGeographyStore(JdbcClient jdbc, PlatformTransactionManager transactionManager, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setTimeout(10);
        this.json = json;
    }

    @Override
    public <T> T write(UUID owner, Supplier<T> action) {
        return transactions.execute(status -> {
            jdbc.sql("INSERT INTO geography.owner_write_lock VALUES (:owner) ON CONFLICT DO NOTHING")
                    .param("owner", owner).update();
            jdbc.sql("SELECT owner_id FROM geography.owner_write_lock WHERE owner_id = :owner FOR UPDATE")
                    .param("owner", owner).query(UUID.class).single();
            return action.get();
        });
    }

    private JdbcClient.StatementSpec operation(String sql, UUID owner, UUID study, String operation, String key) {
        return jdbc.sql(sql).param("owner", owner).param("study", study).param("operation", operation).param("key", key);
    }

    @Override
    public <T> Optional<T> replay(UUID owner, UUID study, String operation, String key, Object request, Class<T> type) {
        return operation("""
                SELECT request_hash, response FROM geography.operation_receipt
                WHERE owner_id = :owner AND study_id = :study AND operation = :operation AND idempotency_key = :key
                """, owner, study, operation, key).query((row, index) -> {
                    if (!row.getString("request_hash").equals(hash(request))) {
                        throw new Rejection(Problem.CONFLICT, "IDEMPOTENCY_CONFLICT");
                    }
                    return json.readValue(row.getString("response"), type);
                }).optional();
    }

    @Override
    public void remember(UUID owner, UUID study, String operation, String key, Object request, Object result) {
        try {
            operation("""
                    INSERT INTO geography.operation_receipt (owner_id, study_id, operation, idempotency_key,
                        request_hash, response) VALUES (:owner, :study, :operation, :key, :hash, CAST(:result AS jsonb))
                    """, owner, study, operation, key).param("hash", hash(request))
                    .param("result", json.writeValueAsString(result)).update();
        } catch (DuplicateKeyException error) {
            throw new Rejection(Problem.CONFLICT, "IDEMPOTENCY_CONFLICT");
        }
    }

    @Override
    public int countDiscoveries(UUID owner, UUID study, Instant since) {
        String sql = "SELECT count(*) FROM geography.discovery WHERE owner_id = :owner AND retrieved_at >= :since";
        var statement = jdbc.sql(study == null ? sql : sql + " AND study_id = :study")
                .param("owner", owner).param("since", since.atOffset(ZoneOffset.UTC));
        if (study != null) statement.param("study", study);
        return statement.query(Integer.class).single();
    }

    @Override
    public void saveDiscovery(UUID owner, Discovery value) {
        jdbc.sql("""
                INSERT INTO geography.discovery (study_id, id, owner_id, retrieved_at, result)
                VALUES (:study, :id, :owner, :date, CAST(:result AS jsonb))
                """).param("study", value.studyId()).param("id", value.id()).param("owner", owner)
                .param("date", value.retrievedAt().atOffset(ZoneOffset.UTC))
                .param("result", json.writeValueAsString(value)).update();
    }

    @Override
    public Optional<Discovery> discovery(UUID study, UUID id) {
        return jdbc.sql("SELECT result FROM geography.discovery WHERE study_id = :study AND id = :id")
                .param("study", study).param("id", id).query(String.class).optional()
                .map(value -> json.readValue(value, Discovery.class));
    }

    @Override
    public java.util.List<Establishment> latest(UUID study, String category) {
        return jdbc.sql("""
                SELECT record FROM (
                  SELECT DISTINCT ON (id) id, record FROM geography.establishment_revision
                  WHERE study_id = :study ORDER BY id, version DESC
                ) latest WHERE record->>'category' = :category AND record->>'decision' <> 'REJECTED'
                ORDER BY (record->>'decision' = 'PENDING') DESC, id LIMIT 101
                """).param("study", study).param("category", category).query(String.class).list()
                .stream().map(value -> json.readValue(value, Establishment.class)).toList();
    }

    @Override
    public List<Located> nearby(UUID study, Query query, List<Establishment> candidates) {
        // Join before applying the radius. A rejected or corrected feature must not resurface
        // at its original location. Only the latest user decision for this study takes precedence.
        return jdbc.sql("""
                WITH latest AS (
                    SELECT DISTINCT ON (id) id, record, position FROM geography.establishment_revision
                    WHERE study_id = :study ORDER BY id, version DESC
                ), incoming AS (
                    SELECT (entry->>'id')::uuid AS id, entry AS record,
                        ST_SetSRID(ST_MakePoint((entry->'position'->>'longitude')::float8,
                            (entry->'position'->>'latitude')::float8), 4326)::geography AS position
                    FROM jsonb_array_elements(CAST(:candidates AS jsonb)) AS entry
                ), combined AS (
                    SELECT coalesce(latest.record, incoming.record) AS record,
                        CASE WHEN latest.id IS NULL THEN incoming.position ELSE latest.position END AS position,
                        latest.id IS NULL AS imported
                    FROM latest FULL JOIN incoming USING (id)
                    WHERE incoming.id IS NOT NULL OR latest.record->>'origin' IN ('MANUAL','PUBLISHED_EVIDENCE')
                        OR (latest.record->>'origin' = 'OVERTURE_DISCOVERY'
                            AND latest.record->>'decision' IN ('ACCEPTED','CORRECTED'))
                ), origin AS (SELECT ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)::geography AS point)
                SELECT record, ST_Distance(position, point, true) AS meters, imported FROM combined CROSS JOIN origin
                WHERE record->>'decision' <> 'REJECTED' AND ST_DWithin(position, point, :radius, true)
                ORDER BY meters, imported, (record->>'decision' = 'PENDING'), record->>'id'
                """).param("study", study).param("candidates", json.writeValueAsString(candidates))
                .param("lat", query.center().latitude()).param("lon", query.center().longitude())
                .param("radius", query.radiusM()).query((row, index) -> new Located(
                        json.readValue(row.getString("record"), Establishment.class),
                        row.getDouble("meters"), row.getBoolean("imported"))).list();
    }

    @Override
    public Optional<Establishment> establishment(UUID study, UUID id) {
        return jdbc.sql("""
                SELECT record FROM geography.establishment_revision WHERE study_id = :study AND id = :id
                ORDER BY version DESC LIMIT 1
                """).param("study", study).param("id", id).query(String.class).optional()
                .map(value -> json.readValue(value, Establishment.class));
    }

    @Override
    public List<UUID> activeEstablishments(Scope scope, List<UUID> ids) {
        // Filter after choosing the latest revision so a rejection cannot expose an older approval.
        return jdbc.sql("""
                SELECT id FROM (
                    SELECT DISTINCT ON (id) id, record, position
                    FROM geography.establishment_revision WHERE study_id = :study AND id IN (:ids)
                    ORDER BY id, version DESC
                ) current_rows
                WHERE record->>'decision' IN ('ACCEPTED', 'CORRECTED') AND record->>'category' = :activity
                AND (position IS NULL OR ST_DWithin(position,
                    ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)::geography, :radius))
                ORDER BY id
                """).param("study", scope.studyId()).param("ids", ids).param("activity", scope.activityCode())
                .param("lon", scope.center().longitude()).param("lat", scope.center().latitude())
                .param("radius", scope.maxRadiusM()).query(UUID.class).list();
    }

    @Override
    public void insertCandidate(Establishment value) { insertRevision(value, true); }

    @Override
    public void appendEstablishment(Establishment value) { insertRevision(value, false); }

    private void insertRevision(Establishment value, boolean ignoreDuplicate) {
        String sql = """
                INSERT INTO geography.establishment_revision (study_id, id, version, position, record)
                VALUES (:study, :id, :version,
                    ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)::geography, CAST(:record AS jsonb))
                """;
        Point point = value.position();
        jdbc.sql(ignoreDuplicate ? sql + " ON CONFLICT DO NOTHING" : sql)
                .param("study", value.studyId()).param("id", value.id()).param("version", value.version())
                .param("lon", point == null ? null : point.longitude(), Types.DOUBLE)
                .param("lat", point == null ? null : point.latitude(), Types.DOUBLE)
                .param("record", json.writeValueAsString(value)).update();
    }

    @Override
    public boolean savePublicationItem(UUID study, UUID establishment, Published item) {
        var exact = jdbc.sql("""
                SELECT item FROM geography.publication_item WHERE study_id = :study
                AND evidence_id = :evidence AND evidence_version = :version
                """).param("study", study).param("evidence", item.evidenceId()).param("version", item.evidenceVersion())
                .query(String.class).optional();
        if (exact.isPresent()) {
            if (!item.equals(json.readValue(exact.get(), Published.class))) {
                throw new Rejection(Problem.CONFLICT, "EVIDENCE_REVISION_CONFLICT");
            }
            return false;
        }
        var newer = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM geography.publication_item WHERE study_id = :study
                    AND evidence_id = :evidence AND evidence_version > :version)
                """).param("study", study).param("evidence", item.evidenceId()).param("version", item.evidenceVersion())
                .query(Boolean.class).single();
        if (newer) throw new Rejection(Problem.STALE, "STALE_EVIDENCE_REVISION");
        jdbc.sql("""
                INSERT INTO geography.publication_item (study_id, establishment_id, evidence_id, evidence_version, item)
                VALUES (:study, :id, :evidence, :version, CAST(:item AS jsonb))
                """).param("study", study).param("id", establishment).param("evidence", item.evidenceId())
                .param("version", item.evidenceVersion()).param("item", json.writeValueAsString(item)).update();
        return true;
    }

    @Override
    public double distance(Point first, Point second) {
        return jdbc.sql("""
                SELECT ST_Distance(ST_SetSRID(ST_MakePoint(:lon1,:lat1),4326)::geography,
                                   ST_SetSRID(ST_MakePoint(:lon2,:lat2),4326)::geography, true)
                """).param("lon1", first.longitude()).param("lat1", first.latitude())
                .param("lon2", second.longitude()).param("lat2", second.latitude()).query(Double.class).single();
    }

    private String hash(Object request) {
        try {
            byte[] body = json.writeValueAsString(Objects.requireNonNull(request)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
