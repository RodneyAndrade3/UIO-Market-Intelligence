package ec.uio.surveys.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.contracts.surveys.v1.OwnerAction;
import ec.uio.contracts.surveys.v1.OwnerRequest;
import ec.uio.contracts.surveys.v1.PublicRequest;
import ec.uio.contracts.surveys.v1.SurveyReply;
import ec.uio.surveys.adapters.out.StudyAuthorization;
import ec.uio.surveys.application.PublicationStore;
import ec.uio.surveys.application.Publications;
import ec.uio.surveys.application.QuestionnaireStore;
import ec.uio.surveys.application.SurveyDrafts;
import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.AnswerType;
import ec.uio.surveys.domain.Questionnaire.Approval;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.Question;
import ec.uio.surveys.domain.Questionnaire.RecruitmentPlan;
import ec.uio.surveys.domain.Questionnaire.Revision;
import ec.uio.surveys.domain.Questionnaire.Study;
import ec.uio.surveys.domain.SurveyResponses;
import ec.uio.surveys.domain.SurveyResponses.Receipt;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Window;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SurveyCommandTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Instant NOW = Instant.parse("2026-06-15T10:00:00Z");
    private static final String PUBLISH = """
            {"version":2,"opensAt":"2026-06-15T10:00:00Z","closesAt":"2026-06-16T10:00:00Z","noticeVersion":"v1"}
            """;
    private static final String ENTRY = """
            {"requestId":"dead0001-0000-4000-8000-000000000001","version":2,
             "noticeVersion":"v1","accepted":true,"answers":[{"position":1,"values":["Sí"]}]}
            """;
    private final UUID id = UUID.randomUUID();
    private final Actor actor = new Actor(UUID.randomUUID(), true, true, true);
    private final Study study = new Study(UUID.randomUUID(), actor.accountId());
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(study.id().toString())
            .setExpected(StudyRevision.newBuilder().setStudyVersion(2).setControlEpoch(1))
            .setActor(ec.uio.contracts.studies.v1.Actor.newBuilder().setAccountId(actor.accountId().toString())
                    .setVerified(true).setActive(true).addRoles("STUDY_OWNER")).build();
    private final StudyAuthorization authority = mock(StudyAuthorization.class);
    private final QuestionnaireStore drafts = mock(QuestionnaireStore.class);
    private final PublicationStore store = mock(PublicationStore.class);
    private final SurveyRpc rpc = new SurveyRpc(authority, new Publications(
            new SurveyDrafts(drafts, Clock.fixed(NOW, ZoneOffset.UTC)), store));

    @BeforeEach
    void authorizeStudy() {
        var owner = new StudyAuthorization.Owner(actor, study);
        when(authority.resolve(access, true)).thenReturn(owner);
        when(authority.resolve(access, false)).thenReturn(owner);
    }

    @Test
    void ownerCommandsSeparateReadsFromWritesAndKeepVersionChecks() throws Exception {
        var content = new Content("Café", List.of(), null);
        when(drafts.find(study, id)).thenReturn(Questionnaire.restore(new Revision(id, study.id(), 1, content, null)));
        var created = owner(OwnerAction.CREATE, "", """
                {"content":{"title":"Café","questions":[]}}
                """).success();
        verify(drafts).insert(study, new Revision(UUID.fromString(created.get("id").asString()), study.id(), 1, content, null));
        verify(authority).resolve(access, true);
        assertEquals("Café", owner(OwnerAction.READ, id.toString(), "").success().at("/content/title").asString());
        verify(authority).resolve(access, false);
        owner(OwnerAction.APPROVE, id.toString(), """
                {"version":1,"audienceConfirmed":false}
                """).failure(Status.Code.FAILED_PRECONDITION);
        var edit = owner(OwnerAction.EDIT, id.toString(), """
                {"version":1,"content":{"title":"Updated","questions":[]}}
                """).success();
        assertEquals(2, edit.get("version").asInt());
        verify(drafts).replace(study, 1, new Revision(id, study.id(), 2, new Content("Updated", List.of(), null), null));
    }

    @Test
    void publicationReturnsCapabilityButOnlyPassesItsDigestToStorage() throws Exception {
        var content = new Content("Café", List.of(new Question("¿Te gusta?", "Preferences", "Pilot",
                AnswerType.SINGLE_CHOICE, List.of("Sí", "No"), true)), new RecruitmentPlan("Clients", "Direct", 20, "Pilot"));
        var revision = new Revision(id, study.id(), 2, content, new Approval(actor.accountId(), NOW));
        when(drafts.find(study, id)).thenReturn(Questionnaire.restore(revision));
        String token = owner(OwnerAction.PUBLISH, id.toString(), PUBLISH).success().get("token").asString();
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        verify(store).publish(study, id, 2, new Window(NOW, NOW.plusSeconds(86400), "v1"), digest);

        when(store.form(digest)).thenReturn(SurveyResponses.form(content, 2, "v1"));
        var form = publicCall(token, false, "").success();
        assertEquals("Café", form.get("title").asString());
        assertEquals("¿Te gusta?", form.at("/prompts/0/prompt").asString());
        assertNull(form.at("/prompts/0").get("rationale"));
        assertNull(form.get("studyId"));
        assertNull(form.get("approval"));
        assertNull(form.get("recruitment"));
        var receipt = new Receipt(UUID.randomUUID(), NOW);
        var submission = JSON.readValue(ENTRY, Submission.class);
        when(store.submit(digest, submission)).thenReturn(receipt);
        assertEquals(receipt.id().toString(), publicCall(token, true, ENTRY).success().get("id").asString());
        String changed = ENTRY.replace("Sí", "No");
        when(store.submit(digest, JSON.readValue(changed, Submission.class)))
                .thenThrow(new IllegalStateException("REQUEST_CONFLICT"));
        publicCall(token, true, changed).failure(Status.Code.ALREADY_EXISTS);
        when(store.form(digest)).thenThrow(new IllegalStateException("SURVEY_RATE_LIMIT"));
        publicCall(token, false, "").failure(Status.Code.RESOURCE_EXHAUSTED);
    }

    @Test
    void stopCommandsPreserveDifferentReasons() throws Exception {
        owner(OwnerAction.CLOSE, id.toString(), "{}").success();
        verify(store).stop(study, id, Stop.CLOSED);
        owner(OwnerAction.REVOKE, id.toString(), "").success();
        verify(store).stop(study, id, Stop.REVOKED);
    }

    @Test
    void malformedCommandsFailBeforeAnyPersistence() {
        owner(OwnerAction.UNSPECIFIED, "", "").failure(Status.Code.INVALID_ARGUMENT);
        owner(OwnerAction.LIST, id.toString(), "").failure(Status.Code.INVALID_ARGUMENT);
        owner(OwnerAction.READ, "", "").failure(Status.Code.INVALID_ARGUMENT);
        owner(OwnerAction.READ, "1-1-1-1-1", "").failure(Status.Code.INVALID_ARGUMENT);
        owner(OwnerAction.CREATE, "", "{}").failure(Status.Code.INVALID_ARGUMENT);
        for (String invalid : List.of("{}", "{\"opensAt\":\"today\"}", PUBLISH.replace("v1", "v2"),
                PUBLISH.replace("2026-06-15", "invalid"))) {
            owner(OwnerAction.PUBLISH, id.toString(), invalid).failure(Status.Code.INVALID_ARGUMENT);
        }
        publicCall("short", false, "").failure(Status.Code.NOT_FOUND);
        publicCall("a".repeat(43), true, ENTRY.replace("v1", "v2")).failure(Status.Code.INVALID_ARGUMENT);
        verifyNoInteractions(drafts, store);
    }

    @Test
    void storageAndAuthorityErrorsAreMappedWithoutLeakingDetails() throws Exception {
        when(drafts.list(study, NOW)).thenThrow(new SQLException("private database details"));
        owner(OwnerAction.LIST, "", "").failure(Status.Code.UNAVAILABLE);
        when(store.summary(study, id)).thenThrow(new Questionnaire.PrivateResourceNotFound());
        owner(OwnerAction.SUMMARY, id.toString(), "").failure(Status.Code.NOT_FOUND);
        when(authority.resolve(access, false)).thenThrow(Status.PERMISSION_DENIED.withDescription("private").asRuntimeException(),
                Status.DEADLINE_EXCEEDED.asRuntimeException());
        owner(OwnerAction.READ, id.toString(), "").failure(Status.Code.NOT_FOUND);
        owner(OwnerAction.READ, id.toString(), "").failure(Status.Code.UNAVAILABLE);
    }

    private Reply owner(OwnerAction action, String surveyId, String payload) {
        var reply = new Reply();
        rpc.owner(OwnerRequest.newBuilder().setAccess(access).setId(surveyId).setAction(action)
                .setPayload(ByteString.copyFromUtf8(payload)).build(), reply);
        return reply;
    }

    private Reply publicCall(String token, boolean submit, String payload) {
        var reply = new Reply();
        rpc.publicForm(PublicRequest.newBuilder().setToken(token).setSubmit(submit)
                .setPayload(ByteString.copyFromUtf8(payload)).build(), reply);
        return reply;
    }

    private static final class Reply implements StreamObserver<SurveyReply> {
        private SurveyReply payload;
        private Status error;
        private boolean completed;

        @Override public void onNext(SurveyReply value) { payload = value; }
        @Override public void onError(Throwable cause) { error = Status.fromThrowable(cause); }
        @Override public void onCompleted() { completed = true; }

        JsonNode success() {
            assertNull(error);
            assertTrue(completed);
            return JSON.readTree(payload.getPayload().toByteArray());
        }

        void failure(Status.Code expected) {
            assertNull(payload);
            assertFalse(completed);
            assertEquals(expected, error.getCode());
            assertEquals("SURVEY_" + expected, error.getDescription());
        }
    }
}
