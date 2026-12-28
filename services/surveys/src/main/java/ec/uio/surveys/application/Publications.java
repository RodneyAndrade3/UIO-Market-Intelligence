package ec.uio.surveys.application;

import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Study;
import ec.uio.surveys.domain.SurveyResponses;
import ec.uio.surveys.domain.SurveyResponses.Form;
import ec.uio.surveys.domain.SurveyResponses.Receipt;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Summary;
import ec.uio.surveys.domain.SurveyResponses.Window;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.Base64;
import java.util.UUID;

public record Publications(SurveyDrafts drafts, PublicationStore store) {
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Return the public capability once. Only a digest reaches the database. */
    public String publish(Actor actor, Study study, UUID id, long version, Window window) throws SQLException {
        SurveyResponses.requireApproved(drafts.read(actor, study, id), version, window, drafts.clock().instant());
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        store.publish(study, id, version, window, digest(token));
        return token;
    }

    public void stop(Actor actor, Study study, UUID id, Stop reason) throws SQLException {
        Questionnaire.requireOwner(actor, study);
        if (reason == null) throw new IllegalArgumentException("STOP_REASON_REQUIRED");
        store.stop(study, id, reason);
    }

    public Summary summary(Actor actor, Study study, UUID id) throws SQLException {
        Questionnaire.requireOwner(actor, study);
        return store.summary(study, id);
    }

    public Form form(String token) throws SQLException {
        return store.form(digest(token));
    }

    public Receipt submit(String token, Submission submission) throws SQLException {
        return store.submit(digest(token), submission);
    }

    private static byte[] digest(String token) {
        if (token == null || !token.matches("[a-zA-Z0-9_-]{43}")) throw new PrivateResourceNotFound();
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
