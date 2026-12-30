package ec.uio.surveys.adapters.out;

import ec.uio.surveys.application.PublicationStore;
import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Study;
import ec.uio.surveys.domain.SurveyResponses;
import ec.uio.surveys.domain.SurveyResponses.Form;
import ec.uio.surveys.domain.SurveyResponses.Receipt;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Summary;
import ec.uio.surveys.domain.SurveyResponses.Window;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.UUID;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

public final class PostgresPublications implements PublicationStore {
    private final DataSource database;
    private final Clock clock;
    private final int attemptsPerMinute;
    private final JsonMapper json = new JsonMapper();

    public PostgresPublications(DataSource database, Clock clock, int attemptsPerMinute) {
        if (attemptsPerMinute < 1) throw new IllegalArgumentException("RATE_LIMIT_REQUIRED");
        this.database = database;
        this.clock = clock;
        this.attemptsPerMinute = attemptsPerMinute;
    }

    @Override
    public void publish(Study study, UUID id, long version, Window window, byte[] digest) throws SQLException {
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                INSERT INTO surveys.publication(questionnaire_id, version, content, token_digest,
                    notice_version, opens_at, closes_at)
                SELECT id, version, content, ?, ?, ?, ? FROM surveys.questionnaire
                WHERE id = ? AND study_id = ? AND owner_account_id = ? AND approved_by = owner_account_id
                    AND version = ? ON CONFLICT (questionnaire_id) DO NOTHING
                """)) {
            query.setBytes(1, digest);
            query.setString(2, window.noticeVersion());
            query.setTimestamp(3, Timestamp.from(window.opensAt()));
            query.setTimestamp(4, Timestamp.from(window.closesAt()));
            query.setObject(5, id);
            query.setObject(6, study.id());
            query.setObject(7, study.ownerAccountId());
            query.setLong(8, version);
            if (query.executeUpdate() != 1) throw new IllegalStateException("PUBLICATION_CONFLICT");
        }
    }

    @Override
    public void stop(Study study, UUID id, Stop reason) throws SQLException {
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                UPDATE surveys.publication p SET stopped_at = ?, stop_reason = ?
                FROM surveys.questionnaire q WHERE p.questionnaire_id = q.id
                AND q.id = ? AND q.study_id = ? AND q.owner_account_id = ? AND p.stopped_at IS NULL
                """)) {
            query.setTimestamp(1, Timestamp.from(clock.instant()));
            query.setString(2, reason.name());
            query.setObject(3, id);
            query.setObject(4, study.id());
            query.setObject(5, study.ownerAccountId());
            if (query.executeUpdate() != 1) throw new PrivateResourceNotFound();
        }
    }

    @Override
    public Summary summary(Study study, UUID id) throws SQLException {
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                SELECT p.version, p.notice_version, p.content,
                    (SELECT jsonb_agg(r.submission ORDER BY r.ordinal) FROM surveys.response r
                     WHERE r.questionnaire_id = p.questionnaire_id) AS responses
                FROM surveys.publication p JOIN surveys.questionnaire q ON q.id = p.questionnaire_id
                WHERE q.id = ? AND q.study_id = ? AND q.owner_account_id = ?
                """)) {
            query.setObject(1, id);
            query.setObject(2, study.id());
            query.setObject(3, study.ownerAccountId());
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new PrivateResourceNotFound();
                var content = json.readValue(row.getString("content"), Content.class);
                String responses = row.getString("responses");
                var entries = new ArrayList<Submission>();
                if (responses != null) {
                    for (var item : json.readTree(responses)) entries.add(json.treeToValue(item, Submission.class));
                }
                return SurveyResponses.summarize(content, row.getLong("version"), row.getString("notice_version"), entries);
            }
        }
    }

    private record Snapshot(UUID id, long version, Content content, String notice) {}

    /** This lock serializes submissions with close/revoke and all other submissions for this form. */
    private Snapshot lock(Connection conn, byte[] digest) throws SQLException {
        try (var query = conn.prepareStatement("""
                SELECT questionnaire_id, version, content, notice_version, opens_at, closes_at, stop_reason
                FROM surveys.publication WHERE token_digest = ? FOR UPDATE
                """)) {
            query.setBytes(1, digest);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new PrivateResourceNotFound();
                String notice = row.getString("notice_version");
                String reason = row.getString("stop_reason");
                new Window(row.getTimestamp("opens_at").toInstant(), row.getTimestamp("closes_at").toInstant(), notice)
                        .requireActive(clock.instant(), reason == null ? null : Stop.valueOf(reason));
                return new Snapshot(row.getObject("questionnaire_id", UUID.class), row.getLong("version"),
                        json.readValue(row.getString("content"), Content.class), notice);
            }
        }
    }

    private void countAttempt(Connection conn, UUID id) throws SQLException {
        var minute = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MINUTES));
        try (var query = conn.prepareStatement("""
                UPDATE surveys.publication SET rate_minute = ?,
                    rate_attempts = CASE WHEN rate_minute = ? THEN rate_attempts + 1 ELSE 1 END
                WHERE questionnaire_id = ? AND (rate_minute IS DISTINCT FROM ? OR rate_attempts < ?)
                """)) {
            query.setTimestamp(1, minute);
            query.setTimestamp(2, minute);
            query.setObject(3, id);
            query.setTimestamp(4, minute);
            query.setInt(5, attemptsPerMinute);
            if (query.executeUpdate() != 1) throw new IllegalStateException("SURVEY_RATE_LIMIT");
        }
    }

    @Override
    public Form form(byte[] digest) throws SQLException {
        try (var conn = database.getConnection()) {
            conn.setAutoCommit(false);
            try {
                var snapshot = lock(conn, digest);
                countAttempt(conn, snapshot.id());
                conn.commit();
                return SurveyResponses.form(snapshot.content(), snapshot.version(), snapshot.notice());
            } catch (SQLException | RuntimeException error) {
                conn.rollback();
                throw error;
            }
        }
    }

    @Override
    public Receipt submit(byte[] digest, Submission submission) throws SQLException {
        try (var conn = database.getConnection()) {
            conn.setAutoCommit(false);
            try {
                var snapshot = lock(conn, digest);
                countAttempt(conn, snapshot.id());
                Receipt result;
                try {
                    SurveyResponses.validate(snapshot.content(), snapshot.version(), snapshot.notice(), submission);
                    result = receive(conn, snapshot.id(), submission);
                } catch (IllegalArgumentException | IllegalStateException rejected) {
                    // Rejected input consumes an attempt. No response has been inserted at this point.
                    conn.commit();
                    throw rejected;
                }
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                conn.rollback();
                throw error;
            }
        }
    }

    private Receipt receive(Connection conn, UUID id, Submission submission) throws SQLException {
        try (var query = conn.prepareStatement("""
                SELECT receipt_id, recorded_at, submission FROM surveys.response
                WHERE questionnaire_id = ? AND request_id = ?
                """)) {
            query.setObject(1, id);
            query.setObject(2, submission.requestId());
            try (var row = query.executeQuery()) {
                if (row.next()) {
                    if (!submission.equals(json.readValue(row.getString("submission"), Submission.class))) {
                        throw new IllegalStateException("REQUEST_CONFLICT");
                    }
                    return new Receipt(row.getObject("receipt_id", UUID.class), row.getTimestamp("recorded_at").toInstant());
                }
            }
        }
        var receipt = new Receipt(UUID.randomUUID(), clock.instant().truncatedTo(ChronoUnit.MICROS));
        try (var query = conn.prepareStatement("""
                INSERT INTO surveys.response(receipt_id, questionnaire_id, version, notice_version, request_id,
                    recorded_at, submission, ordinal)
                SELECT ?, ?, ?, ?, ?, ?, ?::jsonb, COALESCE(MAX(ordinal), 0) + 1 FROM surveys.response
                WHERE questionnaire_id = ? HAVING COALESCE(MAX(ordinal), 0) < ?
                """)) {
            query.setObject(1, receipt.id());
            query.setObject(2, id);
            query.setLong(3, submission.version());
            query.setString(4, submission.noticeVersion());
            query.setObject(5, submission.requestId());
            query.setTimestamp(6, Timestamp.from(receipt.recordedAt()));
            query.setString(7, json.writeValueAsString(submission));
            query.setObject(8, id);
            query.setInt(9, Questionnaire.MAX_RESPONSES);
            if (query.executeUpdate() != 1) throw new IllegalStateException("RESPONSE_LIMIT_REACHED");
            return receipt;
        }
    }
}
