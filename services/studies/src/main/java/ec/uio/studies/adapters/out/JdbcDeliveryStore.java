package ec.uio.studies.adapters.out;

import ec.uio.studies.application.DeliveryStore;
import ec.uio.studies.domain.StudyCreated;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

public final class JdbcDeliveryStore implements DeliveryStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String environment;
    private final int maxAttempts;
    private final Duration backoff;
    private final Duration lease;
    private final JsonMapper json = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    public JdbcDeliveryStore(JdbcTemplate jdbc, TransactionTemplate transaction, String environment,
                             int maxAttempts, Duration backoff, Duration lease) {
        if (maxAttempts < 1 || maxAttempts > 20 || backoff.isNegative() || backoff.isZero()
                || lease.compareTo(Duration.ofSeconds(30)) < 0) throw new IllegalArgumentException("Invalid retry policy");
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transaction.getTransactionManager());
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.environment = environment;
        this.maxAttempts = maxAttempts; this.backoff = backoff; this.lease = lease;
    }
    @Override public UUID receive(String topic, int partition, long offset, String key, String body) {
        UUID id = UUID.nameUUIDFromBytes((topic + ":" + partition + ":" + offset).getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO studies.event_inbox(id,topic,partition_id,record_offset,record_key,body)
                VALUES (?,?,?,?,?,?) ON CONFLICT (topic,partition_id,record_offset) DO NOTHING
                """, id, topic, partition, offset, key, body == null ? "null" : body);
        return id;
    }
    @Override public boolean settled(UUID inboxId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT delivery_state IN ('DELIVERED','FAILED') FROM studies.event_inbox WHERE id = ?
                """, Boolean.class, inboxId));
    }
    @Override public Optional<Work> claim(Stage stage) {
        String table = table(stage);
        String id = idColumn(stage);
        return transaction.execute(status -> {
            transactionLimits();
            // Crashes after reserving the last attempt must also terminate durably.
            jdbc.update("UPDATE " + table + " SET delivery_state='FAILED', last_error='LeaseExhausted' "
                    + "WHERE delivery_state='IN_FLIGHT' AND lease_until < now() AND attempts >= ?", maxAttempts);
            var rows = jdbc.queryForList("SELECT " + id + " AS id FROM " + table
                    + " WHERE attempts < ? AND ((delivery_state='PENDING' AND next_attempt_at <= now())"
                    + " OR (delivery_state='IN_FLIGHT' AND lease_until < now()))"
                    + " ORDER BY next_attempt_at," + id + " FOR UPDATE SKIP LOCKED LIMIT 1", maxAttempts);
            if (rows.isEmpty()) return Optional.empty();
            UUID workId = (UUID) rows.getFirst().get("id");
            UUID token = UUID.randomUUID();
            jdbc.update("UPDATE " + table + " SET delivery_state='IN_FLIGHT', attempts=attempts+1,"
                    + " lease_token=?, lease_until=now() + (? * interval '1 millisecond') WHERE " + id + "=?",
                    token, lease.toMillis(), workId);
            int attempt = jdbc.queryForObject("SELECT attempts FROM " + table + " WHERE " + id + "=?", Integer.class, workId);
            String body = stage == Stage.FACT ? fact(workId) : jdbc.queryForObject(
                    "SELECT body::text FROM " + table + " WHERE " + id + "=?", String.class, workId);
            return Optional.of(new Work(workId, token, attempt, body));
        });
    }
    private String fact(UUID id) {
        return jdbc.queryForObject("""
                SELECT jsonb_build_object('eventId',event_id,'eventType',event_type,'schemaVersion',schema_version,
                'environment',environment,'aggregateId',aggregate_id,'aggregateVersion',aggregate_version,
                'correlationId',correlation_id,'occurredAt',occurred_at,'payload',payload)::text
                FROM studies.outbox WHERE event_id=?
                """, String.class, id);
    }
    @Override public void project(Work work) {
        // Invalid or oversized input follows the same durable retry budget.
        if (work.body().length() > 65536) throw new IllegalArgumentException("Oversized event");
        var event = json.readValue(work.body(), StudyCreated.class);
        event.validate(environment);
        transaction.executeWithoutResult(status -> {
            transactionLimits();
            var active = jdbc.queryForList("""
                    SELECT record_key FROM studies.event_inbox WHERE id=? AND lease_token=?
                    AND delivery_state='IN_FLIGHT' FOR UPDATE
                    """, work.id(), work.token());
            if (active.isEmpty()) return;
            if (!event.aggregateId().toString().equals(active.getFirst().get("record_key"))) {
                throw new IllegalArgumentException("Invalid aggregate key");
            }
            int inserted = jdbc.update("""
                    INSERT INTO studies.event_receipt(environment,event_id,event_body) VALUES (?,?,?::jsonb)
                    ON CONFLICT DO NOTHING
                    """, event.environment(), event.eventId(), work.body());
            if (inserted == 0) {
                boolean same = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT event_body = ?::jsonb FROM studies.event_receipt WHERE environment=? AND event_id=?
                        """, Boolean.class, work.body(), event.environment(), event.eventId()));
                if (!same) throw new IllegalArgumentException("Conflicting event identity");
            } else {
                UUID commandId = UUID.nameUUIDFromBytes(("NotifyStudyRegistered:v1:" + event.environment()
                        + ":" + event.eventId()).getBytes(StandardCharsets.UTF_8));
                String body = json.writeValueAsString(Map.of(
                        "commandId", commandId, "commandType", "NotifyStudyRegistered", "schemaVersion", 1,
                        "environment", event.environment(), "eventId", event.eventId(),
                        "correlationId", event.correlationId(), "occurredAt", event.occurredAt(),
                        "recipient", "n8n.study-registration.v1", "payload", Map.of(
                                "studyId", event.aggregateId(), "ownerAccountId", event.payload().study().ownerAccountId())));
                jdbc.update("""
                        INSERT INTO studies.notification_command(command_id,environment,event_id,body) VALUES (?,?,?,?::jsonb)
                        """, commandId, event.environment(), event.eventId(), body);
            }
            // Receipt, logical command and processed inbox state share this local commit.
            complete(Stage.INBOX, work);
        });
    }
    @Override public void complete(Stage stage, Work work) {
        String timestamp = switch (stage) {
            case FACT -> "published_at";
            case INBOX -> "completed_at";
            case COMMAND -> "dispatched_at";
        };
        jdbc.update("UPDATE " + table(stage) + " SET delivery_state='DELIVERED', " + timestamp
                + "=now(), lease_until=NULL, last_error=NULL WHERE " + idColumn(stage)
                + "=? AND lease_token=? AND delivery_state='IN_FLIGHT'", work.id(), work.token());
    }
    @Override public void fail(Stage stage, Work work, String reason) {
        long delay = Math.min(300_000L, backoff.toMillis() * (1L << (work.attempt() - 1)));
        jdbc.update("UPDATE " + table(stage) + " SET delivery_state=?, next_attempt_at=?, lease_until=NULL, last_error=?"
                + " WHERE " + idColumn(stage) + "=? AND lease_token=? AND delivery_state='IN_FLIGHT'",
                work.attempt() >= maxAttempts ? "FAILED" : "PENDING", Timestamp.from(Instant.now().plusMillis(delay)),
                reason, work.id(), work.token());
    }
    private static String table(Stage stage) {
        return switch (stage) {
            case FACT -> "studies.outbox";
            case INBOX -> "studies.event_inbox";
            case COMMAND -> "studies.notification_command";
        };
    }
    private void transactionLimits() {
        jdbc.execute("SET LOCAL lock_timeout = '3s'");
        jdbc.execute("SET LOCAL statement_timeout = '10s'");
    }
    private static String idColumn(Stage stage) {
        return switch (stage) { case FACT -> "event_id"; case INBOX -> "id"; case COMMAND -> "command_id"; };
    }
}
