package ec.uio.surveys.application;

import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Approval;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.Revision;
import ec.uio.surveys.domain.Questionnaire.Study;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface QuestionnaireStore {
    record Item(UUID id, UUID studyId, long version, Content content, Approval approval, String status) {}

    List<Item> list(Study study, Instant now) throws SQLException;
    void insert(Study study, Revision draft) throws SQLException;
    Questionnaire find(Study study, UUID id) throws SQLException;
    void replace(Study study, long expectedVersion, Revision next) throws SQLException;
}
