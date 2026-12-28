package ec.uio.accountsaccess.adapters.in;

import static ec.uio.accountsaccess.adapters.in.GapCommands.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.contracts.analysis.v1.AssessRequest;
import ec.uio.contracts.analysis.v1.DecisionRequest;
import ec.uio.contracts.analysis.v1.GapAnalysisGrpc.GapAnalysisBlockingStub;
import ec.uio.contracts.analysis.v1.PlanReply;
import ec.uio.contracts.analysis.v1.PlanRequest;
import ec.uio.contracts.evidence.v1.Action;
import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.EvidenceResponse;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc.SourcesEvidenceBlockingStub;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc.StudiesBlockingStub;
import ec.uio.contracts.studies.v1.Study;
import ec.uio.contracts.studies.v1.StudyList;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.yaml.snakeyaml.Yaml;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.core.JacksonException;

class AnalysisControllerTest {
    private static final String SCOPE = "synthetic:quito-pilot";
    private static final String COMMAND = """
            {"studyVersion":1,"evidenceVersion":0,"expectedRevision":2,"topic":"CUSTOMERS","action":"ACCEPT"}
            """.strip();
    private final Account owner = new Account(UUID.randomUUID(), new ExternalIdentity("https://auth.example.test",
            UUID.randomUUID()), true, true, Set.of(Account.Role.STUDY_OWNER));
    private final UUID id = UUID.randomUUID();
    private final StudiesBlockingStub studies = mock(StudiesBlockingStub.class, Answers.RETURNS_SELF);
    private final SourcesEvidenceBlockingStub evidence = mock(SourcesEvidenceBlockingStub.class, Answers.RETURNS_SELF);
    private final GapAnalysisBlockingStub analysis = mock(GapAnalysisBlockingStub.class, Answers.RETURNS_SELF);
    private final AnalysisController api = new AnalysisController(studies, evidence, analysis);

    @BeforeEach void setup() {
        var row = Study.newBuilder().setId(id.toString()).setOwnerAccountId(owner.id().toString())
                .setState("Draft").setObjective("Understand prices").setGeographicReference(SCOPE)
                .setGeographicVersion(1).setSynthetic(true).setCoverage("Quito pilot 500 m").build();
        when(studies.listStudies(any())).thenAnswer(call -> {
            ListStudiesRequest request = call.getArgument(0);
            assertThat(request.getActor().getAccountId()).isEqualTo(owner.id().toString());
            if (request.getOffset() == 0) {
                return StudyList.newBuilder().addStudies(row.toBuilder().setId(UUID.randomUUID().toString()))
                        .setHasMore(true).build();
            }
            assertThat(request.getOffset()).isOne();
            return StudyList.newBuilder().addStudies(row).build();
        });
        when(evidence.execute(any())).thenAnswer(call -> {
            EvidenceRequest request = call.getArgument(0);
            assertThat(request.getAction()).isEqualTo(Action.ANALYSIS_EVIDENCE);
            assertThat(request.getActor().getAccountId()).isEqualTo(owner.id().toString());
            assertThat(request.getStudyId()).isEqualTo(id.toString());
            assertThat(request.getExpected().getControlEpoch()).isEqualTo(4);
            assertThat(request.getExpected().getScopeReference()).isEqualTo(SCOPE);
            assertThat(request.getJsonBody().isEmpty()).isTrue();
            return projection(200, "{\"evidenceVersion\":0,\"observations\":[]}");
        });
    }

    private static EvidenceResponse projection(int status, String body) {
        return EvidenceResponse.newBuilder().setHttpStatus(status).setJsonBody(ByteString.copyFromUtf8(body)).build();
    }

    private static MockHttpServletRequest write(String body) {
        var request = new MockHttpServletRequest();
        request.addHeader("X-Study-Version", "1");
        request.addHeader("X-Study-Control-Epoch", "4");
        request.addHeader("X-Study-Scope", SCOPE);
        request.addHeader("X-Study-Scope-Version", "1");
        request.addHeader("X-Owner-Id", UUID.randomUUID());
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private PlanReply reply(UUID studyId) {
        return PlanReply.newBuilder().setPlanJson("""
                {"cut":{"key":{"studyId":"%s","studyVersion":1,"evidenceVersion":0}},
                 "revision":3,"superseded":false,"recommendations":[]}
                """.formatted(studyId)).build();
    }

    @Test void publishesTheCanonicalOpenApiContract() throws Exception {
        var spec = Files.readString(Path.of("src/main/resources/static/openapi.yaml"));
        assertThat(spec).isEqualToIgnoringNewLines(Files.readString(Path.of("../../contracts/rest/studies-v1.openapi.yaml")));
        Map<String, Object> contract = new Yaml().load(spec);
        var routes = ((Map<?, ?>) contract.get("paths")).keySet();
        String path = "/api/v1/studies/{studyId}/analysis/gaps";
        assertThat(routes.containsAll(Set.of(path, path + "/assess", path + "/decisions"))).isTrue();
    }

    @Test void assemblesTrustedCutAndReusesOnlyTheDerivedIdentity() {
        when(analysis.assess(any())).thenAnswer(call -> {
            AssessRequest request = call.getArgument(0);
            var cut = JSON.readTree(request.getCutJson());
            assertThat(request.getAccess().getActor().getAccountId()).isEqualTo(owner.id().toString());
            assertThat(cut.at("/key/studyId").stringValue()).isEqualTo(id.toString());
            assertThat(cut.at("/key/evidenceVersion").longValue()).isZero();
            assertThat(cut.at("/context/objective").stringValue()).isEqualTo("Understand prices");
            assertThat(cut.at("/context/focus").isNull()).isTrue();
            assertThat(cut.at("/context/coverage").stringValue()).isEqualTo("SYNTHETIC");
            assertThat(cut.at("/context/activity").stringValue()).isEqualTo("cafeteria");
            assertThat(cut.get("observations").isEmpty()).isTrue();
            return reply(id);
        });
        var response = api.assess(owner, id, write("{}"));
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(JSON.readTree(response.getBody()).has("suggestedSurvey")).isFalse();
    }

    @Test void readsExactKeyAndMapsEvidenceVersionSeparatelyFromCut() {
        var read = new MockHttpServletRequest();
        read.addParameter("studyVersion", "1");
        read.addParameter("evidenceVersion", "0");
        when(analysis.getPlan(any())).thenAnswer(call -> {
            PlanRequest request = call.getArgument(0);
            assertThat(request.getAccess().getActor().getAccountId()).isEqualTo(owner.id().toString());
            assertThat(request.getEvidenceVersion()).isZero();
            return reply(id);
        });
        assertThat(api.read(owner, id, read).getStatusCode().value()).isEqualTo(200);
        UUID link = UUID.randomUUID();
        when(analysis.decide(any())).thenAnswer(call -> {
            DecisionRequest request = call.getArgument(0);
            assertThat(request.getExpectedRevision()).isEqualTo(2);
            assertThat(request.getPlan().getEvidenceVersion()).isZero();
            assertThat(request.getEvidenceId()).isEqualTo(link.toString());
            assertThat(request.getEvidenceVersion()).isEqualTo(9);
            return reply(id);
        });
        api.decide(owner, id, write(COMMAND.replace("ACCEPT\"", "COMPLETE\",\"evidenceId\":\"" + link + "\",\"evidenceRevision\":9")));
    }

    @Test void acceptsOnlyValidActionsAndRejectsClientSuppliedCuts() {
        for (String payload : new String[] {"{\"cut\":{}}", "{\"actor\":{}}", "[]", "{} {}", "{\"x\":0,\"x\":1}"}) {
            assertThatThrownBy(() -> api.assess(owner, id, write(payload)))
                    .isInstanceOfAny(IllegalArgumentException.class, JacksonException.class);
        }
        for (String payload : new String[] {COMMAND.replace("ACCEPT", "EDIT"), COMMAND.replace("ACCEPT", "COMPLETE"),
                COMMAND.replace("ACCEPT", "UNSPECIFIED"), COMMAND.replace("CUSTOMERS", "INCORRECT"),
                COMMAND.replace("0,", "0.0,"), COMMAND.replace("2,", "0,"), COMMAND.replace("}", ",\"text\":\"x\"}"),
                COMMAND.replace("}", ",\"actor\":{}}"), COMMAND.replace("}", ",\"evidenceId\":\"x\"}")}) {
            assertThatThrownBy(() -> api.decide(owner, id, write(payload))).isInstanceOf(IllegalArgumentException.class);
        }
        var duplicate = write("{}");
        duplicate.addHeader("X-Study-Version", "1");
        assertThatThrownBy(() -> api.assess(owner, id, duplicate)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(analysis, studies, evidence);
    }

    @Test void blocksChangedEvidenceAndUnavailableOrMalformedProjections() {
        for (var response : new EvidenceResponse[] {projection(404, "{}"), projection(503, "{}"),
                projection(200, "{\"evidenceVersion\":1,\"observations\":[]}"),
                projection(200, "{\"evidenceVersion\":0,\"observations\":[{}]}"), projection(200, "{}")}) {
            doReturn(response).when(evidence).execute(any());
            assertThatThrownBy(() -> api.decide(owner, id, write(COMMAND))).isInstanceOf(StatusRuntimeException.class);
        }
        verifyNoInteractions(analysis);
    }

    @Test void failsClosedOnForeignStudyAndMismatchedReplies() {
        when(analysis.assess(any())).thenReturn(reply(UUID.randomUUID()));
        assertThatThrownBy(() -> api.assess(owner, id, write("{}"))).isInstanceOfSatisfying(StatusRuntimeException.class,
                error -> assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThatThrownBy(() -> api.assess(owner, UUID.randomUUID(), write("{}"))).isInstanceOfSatisfying(
                StatusRuntimeException.class, error -> assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
    }
}
