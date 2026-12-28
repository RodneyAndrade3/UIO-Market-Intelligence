package ec.uio.surveys;

import ec.uio.surveys.adapters.out.PostgresPublications;
import ec.uio.surveys.adapters.out.PostgresQuestionnaires;
import ec.uio.surveys.application.Publications;
import ec.uio.surveys.application.SurveyDrafts;
import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.AnswerType;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Question;
import ec.uio.surveys.domain.Questionnaire.RecruitmentPlan;
import ec.uio.surveys.domain.Questionnaire.Study;
import ec.uio.surveys.domain.SurveyResponses.Answer;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Window;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("postgres")
class SurveyPostgresTest {
    private static SurveyDrafts drafts;
    private static PGSimpleDataSource database;
    private static Publications publications;
    private final Actor owner = new Actor(UUID.randomUUID(), true, true, true);
    private final Study study = new Study(UUID.randomUUID(), owner.accountId());
    private final Content ready = new Content("Café", List.of(new Question("When?", "Schedule", "Offer hours",
            AnswerType.SINGLE_CHOICE, List.of("AM", "PM"), true)), new RecruitmentPlan("Clients", "Direct", 20, "Pilot"));

    @BeforeAll
    static void migrate() {
        var db = new PGSimpleDataSource();
        database = db;
        db.setServerNames(new String[]{"127.0.0.1"});
        db.setPortNumbers(new int[]{Integer.parseInt(System.getenv("SURVEYS_TEST_PORT"))});
        db.setDatabaseName("surveys_test");
        db.setUser("survey_tester");
        db.setPassword(System.getenv("SURVEYS_TEST_PASSWORD"));
        Flyway.configure().dataSource(db).load().migrate();
        drafts = new SurveyDrafts(new PostgresQuestionnaires(db), Clock.systemUTC());
        publications = new Publications(drafts, new PostgresPublications(db, drafts.clock(), 2000));
    }

    @Test
    void incompleteDraftEditedAndApprovedOnce() throws Exception {
        var id = drafts.create(owner, study, new Content("Café", List.of(), null)).id();
        assertThrows(IllegalStateException.class, () -> drafts.approve(owner, study, id, 1, true));
        var updated = drafts.edit(owner, study, id, 1, ready);
        assertEquals(updated, drafts.read(owner, study, id));
        assertThrows(IllegalStateException.class, () -> drafts.approve(owner, study, id, 1, true));
        var approved = drafts.approve(owner, study, id, 2, true);
        assertEquals(approved, drafts.read(owner, study, id));
        assertThrows(IllegalStateException.class, () -> drafts.edit(owner, study, id, 2, ready));
        assertThrows(IllegalStateException.class, () -> drafts.approve(owner, study, id, 2, true));
    }

    @Test
    void wrongParentOrForeignOwnerCannotAccessExistingDraft() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        var other = new Actor(UUID.randomUUID(), true, true, true);
        var foreign = new Study(study.id(), other.accountId());
        var sameOwnerOtherStudy = new Study(UUID.randomUUID(), owner.accountId());
        assertThrows(PrivateResourceNotFound.class, () -> drafts.read(other, foreign, id));
        assertThrows(PrivateResourceNotFound.class, () -> drafts.approve(other, foreign, id, 1, true));
        assertThrows(PrivateResourceNotFound.class, () -> drafts.edit(owner, sameOwnerOtherStudy, id, 1, ready));
        assertThrows(PrivateResourceNotFound.class, () -> drafts.read(owner, study, UUID.randomUUID()));
    }

    @Test
    void fiveSlotsHoldUnderConcurrentCreation() throws Exception {
        assertEquals(5, race(8, () -> drafts.create(owner, study, ready), "SURVEY_LIMIT_REACHED"));
        assertThrows(IllegalStateException.class, () -> drafts.create(owner, study, ready));
        drafts.create(owner, new Study(UUID.randomUUID(), owner.accountId()), ready);
    }

    @Test
    void concurrentEditsKeepOneWinner() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        assertEquals(1, race(4, () -> drafts.edit(owner, study, id, 1, ready), "STALE_QUESTIONNAIRE"));
        assertEquals(2, drafts.read(owner, study, id).version());
    }

    @Test
    void concurrentApprovalsFreezeOnce() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        assertEquals(1, race(4, () -> drafts.approve(owner, study, id, 1, true), "STALE_QUESTIONNAIRE", "ALREADY_APPROVED"));
        assertEquals(owner.accountId(), drafts.read(owner, study, id).approval().accountId());
    }


    @Test
    void onlyExactApprovedVersionCanBePublishedOnce() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        assertThrows(IllegalStateException.class, () -> publications.publish(owner, study, id, 1, window()));
        drafts.approve(owner, study, id, 1, true);
        assertThrows(IllegalStateException.class, () -> publications.publish(owner, study, id, 2, window()));
        String token = publications.publish(owner, study, id, 1, window());
        assertEquals(43, token.length());
        assertEquals("When?", publications.form(token).prompts().getFirst().prompt());
        assertThrows(PrivateResourceNotFound.class, () -> publications.form("A".repeat(43)));
        assertThrows(IllegalStateException.class, () -> publications.publish(owner, study, id, 1, window()));
        assertThrows(IllegalStateException.class, () -> drafts.edit(owner, study, id, 1, ready));
    }

    @Test
    void ownerBoundSummaryAndImmediateRevocationKeepReceiptsPrivate() throws Exception {
        for (Stop reason : Stop.values()) {
            var id = approved();
            var other = new Actor(UUID.randomUUID(), true, true, true);
            var foreign = new Study(study.id(), other.accountId());
            assertThrows(PrivateResourceNotFound.class, () -> publications.publish(other, foreign, id, 1, window()));
            String token = publications.publish(owner, study, id, 1, window());
            var submission = answer(UUID.randomUUID(), "AM");
            publications.submit(token, submission);
            assertThrows(PrivateResourceNotFound.class, () -> publications.summary(other, foreign, id));
            assertThrows(PrivateResourceNotFound.class, () -> publications.stop(other, foreign, id, reason));
            assertThrows(PrivateResourceNotFound.class, () ->
                    publications.summary(owner, new Study(UUID.randomUUID(), owner.accountId()), id));
            publications.stop(owner, study, id, reason);
            assertThrows(PrivateResourceNotFound.class, () -> publications.form(token));
            assertThrows(PrivateResourceNotFound.class, () -> publications.submit(token, submission));
            assertThrows(PrivateResourceNotFound.class, () -> publications.submit(token, answer(UUID.randomUUID(), "PM")));
            assertEquals(1, publications.summary(owner, study, id).received());
        }
    }

    @Test
    void duplicateSubmissionsReturnOriginalReceiptUnderContention() throws Exception {
        var id = approved();
        String token = publications.publish(owner, study, id, 1, window());
        var submission = answer(UUID.randomUUID(), "AM");
        var receipts = ConcurrentHashMap.newKeySet();
        assertEquals(6, race(6, () -> receipts.add(publications.submit(token, submission))));
        assertEquals(1, receipts.size());
        assertThrows(IllegalStateException.class, () -> publications.submit(token, answer(submission.requestId(), "PM")));
        assertEquals(1, publications.summary(owner, study, id).received());
    }

    @Test
    void rateBudgetCountsInvalidAttemptsWithoutStoringThem() throws Exception {
        var limited = new Publications(drafts, new PostgresPublications(database,
                Clock.fixed(Instant.now(), ZoneOffset.UTC), 2));
        var id = approved();
        String token = limited.publish(owner, study, id, 1, window());
        limited.form(token);
        assertThrows(IllegalArgumentException.class, () -> limited.submit(token, answer(UUID.randomUUID(), "Unknown")));
        assertEquals("SURVEY_RATE_LIMIT", assertThrows(IllegalStateException.class, () ->
                limited.submit(token, answer(UUID.randomUUID(), "AM"))).getMessage());
        assertEquals(0, limited.summary(owner, study, id).received());
    }

    @Test
    @Tag("load")
    void boundedLoadAndRaceForLastResponseRetainExactlyFiveHundred() throws Exception {
        var id = approved();
        String token = publications.publish(owner, study, id, 1, window());
        var initial = answer(UUID.randomUUID(), "AM");
        var receipt = publications.submit(token, initial);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var jobs = new ArrayList<Future<?>>();
            for (int i = 0; i < 498; i++) {
                jobs.add(pool.submit(() -> publications.submit(token, answer(UUID.randomUUID(), "PM"))));
            }
            for (var result : jobs) result.get(90, TimeUnit.SECONDS);
        }
        assertEquals(1, race(8, () -> publications.submit(token, answer(UUID.randomUUID(), "AM")), "RESPONSE_LIMIT_REACHED"));
        assertEquals(receipt, publications.submit(token, initial));
        var summary = publications.summary(owner, study, id);
        assertEquals(500, summary.received());
        assertEquals(0, summary.excluded());
        assertEquals(2, summary.questions().getFirst().options().getFirst().votes());
    }

    @Test
    void listingIsScopedAndTracksEachPublicationState() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        assertEquals("DRAFT", drafts.list(owner, study).getFirst().status());
        drafts.approve(owner, study, id, 1, true);
        assertEquals("APPROVED", drafts.list(owner, study).getFirst().status());
        publications.publish(owner, study, id, 1, window());
        assertEquals("PUBLISHED", drafts.list(owner, study).getFirst().status());
        var later = new SurveyDrafts(drafts.store(), Clock.offset(drafts.clock(), java.time.Duration.ofMinutes(15)));
        assertEquals("EXPIRED", later.list(owner, study).getFirst().status());
        var other = new Actor(UUID.randomUUID(), true, true, true);
        assertThrows(PrivateResourceNotFound.class, () -> drafts.list(other, study));
        assertEquals(List.of(), drafts.list(other, new Study(study.id(), other.accountId())));
        publications.stop(owner, study, id, Stop.REVOKED);
        assertEquals("REVOKED", drafts.list(owner, study).getFirst().status());
        var second = approved();
        publications.publish(owner, study, second, 1, window());
        publications.stop(owner, study, second, Stop.CLOSED);
        assertEquals("CLOSED", drafts.list(owner, study).getLast().status());
    }

    private UUID approved() throws Exception {
        var id = drafts.create(owner, study, ready).id();
        drafts.approve(owner, study, id, 1, true);
        return id;
    }

    private static Window window() {
        return new Window(Instant.now().minusSeconds(60), Instant.now().plusSeconds(600), "v1");
    }

    private static Submission answer(UUID key, String choice) {
        return new Submission(key, 1, "v1", true, List.of(new Answer(1, List.of(choice))));
    }

    private static int race(int attempts, Callable<?> operation, String... conflicts) throws Exception {
        var start = new CyclicBarrier(attempts);
        var results = new ArrayList<Future<Integer>>();
        try (var pool = Executors.newFixedThreadPool(attempts)) {
            for (int i = 0; i < attempts; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        operation.call();
                        return 1;
                    } catch (IllegalStateException ex) {
                        if (!List.of(conflicts).contains(ex.getMessage())) throw ex;
                        return 0;
                    }
                }));
            }
            int successes = 0;
            for (var result : results) successes += result.get(20, TimeUnit.SECONDS);
            return successes;
        }
    }
}
