package ec.uio.surveys.application;

import ec.uio.surveys.domain.Questionnaire.Study;
import ec.uio.surveys.domain.SurveyResponses.Form;
import ec.uio.surveys.domain.SurveyResponses.Receipt;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Summary;
import ec.uio.surveys.domain.SurveyResponses.Window;
import java.sql.SQLException;
import java.util.UUID;

public interface PublicationStore {
    void publish(Study study, UUID id, long version, Window window, byte[] digest) throws SQLException;
    void stop(Study study, UUID id, Stop reason) throws SQLException;
    Summary summary(Study study, UUID id) throws SQLException;
    Form form(byte[] digest) throws SQLException;
    Receipt submit(byte[] digest, Submission submission) throws SQLException;
}
