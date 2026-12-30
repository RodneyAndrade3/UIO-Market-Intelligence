package ec.uio.surveys.adapters.out;

import ec.uio.surveys.application.QuestionnaireStore;
import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Approval;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Revision;
import ec.uio.surveys.domain.Questionnaire.Study;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/** Each successful write is a single atomic statement on a fresh auto-commit connection. */
public final class PostgresQuestionnaires implements QuestionnaireStore {
    private final DataSource database;
    private final JsonMapper json = new JsonMapper();

    public PostgresQuestionnaires(DataSource database) { this.database = database; }

    @Override
    public List<Item> list(Study study, Instant now) throws SQLException {
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                SELECT q.id, q.version, q.content, q.approved_by, q.approved_at,
                    CASE WHEN p.stop_reason IS NOT NULL THEN p.stop_reason
                         WHEN p.closes_at <= ? THEN 'EXPIRED'
                         WHEN p.questionnaire_id IS NOT NULL THEN 'PUBLISHED'
                         WHEN q.approved_at IS NOT NULL THEN 'APPROVED'
                         ELSE 'DRAFT' END AS status
                FROM surveys.questionnaire q LEFT JOIN surveys.publication p ON p.questionnaire_id = q.id
                WHERE q.study_id = ? AND q.owner_account_id = ? ORDER BY q.slot
                """)) {
            query.setTimestamp(1, Timestamp.from(now));
            query.setObject(2, study.id());
            query.setObject(3, study.ownerAccountId());
            var result = new ArrayList<Item>();
            try (var row = query.executeQuery()) {
                while (row.next()) {
                    Timestamp approved = row.getTimestamp("approved_at");
                    var approval = approved == null ? null :
                            new Approval(row.getObject("approved_by", UUID.class), approved.toInstant());
                    result.add(new Item(row.getObject("id", UUID.class), study.id(), row.getLong("version"),
                            json.readValue(row.getString("content"), Content.class), approval, row.getString("status")));
                }
            }
            return List.copyOf(result);
        }
    }

    @Override
    public void insert(Study study, Revision draft) throws SQLException {
        if (!study.id().equals(draft.studyId()) || draft.version() != 1 || draft.approval() != null) {
            throw new IllegalArgumentException("INVALID_DRAFT");
        }
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                INSERT INTO surveys.questionnaire(id, study_id, owner_account_id, version, content, slot)
                VALUES (?, ?, ?, 1, ?::jsonb, ?) ON CONFLICT (study_id, slot) DO NOTHING
                """)) {
            query.setObject(1, draft.id());
            query.setObject(2, study.id());
            query.setObject(3, study.ownerAccountId());
            query.setString(4, json.writeValueAsString(draft.content()));
            // A unique slot also protects concurrent creates across independent instances.
            for (int slot = 1; slot <= 5; slot++) {
                query.setInt(5, slot);
                if (query.executeUpdate() == 1) return;
            }
            throw new IllegalStateException("SURVEY_LIMIT_REACHED");
        }
    }

    @Override
    public Questionnaire find(Study study, UUID id) throws SQLException {
        try (var conn = database.getConnection(); var query = conn.prepareStatement("""
                SELECT version, content, approved_by, approved_at FROM surveys.questionnaire
                WHERE id = ? AND study_id = ? AND owner_account_id = ?
                """)) {
            query.setObject(1, id);
            query.setObject(2, study.id());
            query.setObject(3, study.ownerAccountId());
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new PrivateResourceNotFound();
                Timestamp time = row.getTimestamp("approved_at");
                Approval approval = time == null ? null : new Approval(row.getObject("approved_by", UUID.class), time.toInstant());
                Content content = json.readValue(row.getString("content"), Content.class);
                return Questionnaire.restore(new Revision(id, study.id(), row.getLong("version"), content, approval));
            }
        }
    }

    @Override
    public void replace(Study study, long expectedVersion, Revision next) throws SQLException {
        Approval approval = next.approval();
        if (!study.id().equals(next.studyId()) || next.version() != (approval == null
                ? Math.incrementExact(expectedVersion) : expectedVersion)) {
            throw new IllegalArgumentException("INVALID_REVISION");
        }
        String mutation = approval == null
                ? "SET content = ?::jsonb, version = version + 1"
                : "SET approved_by = ?, approved_at = ?";
        String condition = " WHERE id = ? AND study_id = ? AND owner_account_id = ? AND version = ? AND approved_at IS NULL";
        try (var conn = database.getConnection();
                var query = conn.prepareStatement("UPDATE surveys.questionnaire " + mutation + condition)) {
            int pos = 1;
            if (approval == null) {
                query.setString(pos++, json.writeValueAsString(next.content()));
            } else {
                query.setObject(pos++, approval.accountId());
                query.setTimestamp(pos++, Timestamp.from(approval.approvedAt()));
            }
            query.setObject(pos++, next.id());
            query.setObject(pos++, study.id());
            query.setObject(pos++, study.ownerAccountId());
            query.setLong(pos, expectedVersion);
            if (query.executeUpdate() != 1) throw new IllegalStateException("STALE_QUESTIONNAIRE");
        }
    }
}
