package ec.uio.surveys.application;

import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.Revision;
import ec.uio.surveys.domain.Questionnaire.Study;
import java.sql.SQLException;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** Use only after MS-01 actor verification and a fresh authoritative MS-02 scope lookup. */
public record SurveyDrafts(QuestionnaireStore store, Clock clock) {
    public List<QuestionnaireStore.Item> list(Actor actor, Study study) throws SQLException {
        Questionnaire.requireOwner(actor, study);
        return store.list(study, clock.instant());
    }

    public Revision create(Actor actor, Study study, Content content) throws SQLException {
        Questionnaire draft = Questionnaire.draft(actor, study, UUID.randomUUID(), content);
        store.insert(study, draft.read(actor, study));
        return draft.read(actor, study);
    }

    public Revision read(Actor actor, Study study, UUID id) throws SQLException {
        return load(actor, study, id).read(actor, study);
    }

    public Revision edit(Actor actor, Study study, UUID id, long version, Content content) throws SQLException {
        Questionnaire next = load(actor, study, id).edit(actor, study, version, content);
        store.replace(study, version, next.read(actor, study));
        return next.read(actor, study);
    }

    public Revision approve(Actor actor, Study study, UUID id, long version, boolean audienceConfirmed) throws SQLException {
        Questionnaire next = load(actor, study, id).approve(actor, study, version, audienceConfirmed,
                clock.instant().truncatedTo(ChronoUnit.MICROS));
        store.replace(study, version, next.read(actor, study));
        return next.read(actor, study);
    }

    private Questionnaire load(Actor actor, Study study, UUID id) throws SQLException {
        Questionnaire.requireOwner(actor, study);
        return store.find(study, id);
    }
}
