package ec.uio.accountsaccess.adapters.in;

import static ec.uio.accountsaccess.adapters.in.GapCommands.JSON;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.analysis.v1.AssessRequest;
import ec.uio.contracts.analysis.v1.GapAnalysisGrpc.GapAnalysisBlockingStub;
import ec.uio.contracts.analysis.v1.PlanReply;
import ec.uio.contracts.analysis.v1.PlanRequest;
import ec.uio.contracts.evidence.v1.Action;
import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.EvidenceStudyRevision;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc.SourcesEvidenceBlockingStub;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc.StudiesBlockingStub;
import ec.uio.contracts.studies.v1.Study;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.Deadline;
import io.grpc.Status;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/studies/{studyId}/analysis/gaps")
@ConditionalOnProperty(name = "uio.analysis.enabled", havingValue = "true")
final class AnalysisController extends StudyQueryController {
    private final StudiesBlockingStub studies;
    private final SourcesEvidenceBlockingStub evidence;
    private final GapAnalysisBlockingStub analysis;

    AnalysisController(StudiesBlockingStub studies, SourcesEvidenceBlockingStub evidence, GapAnalysisBlockingStub analysis) {
        this.studies = studies;
        this.evidence = evidence;
        this.analysis = analysis;
    }

    @PostMapping(path = "/assess", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> assess(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  HttpServletRequest request) {
        if (!GapCommands.body(request).isEmpty()) throw new IllegalArgumentException();
        var access = GapCommands.write(access(actor, studyId), request);
        var study = pilot(access);
        var projection = projection(access);
        var key = PlanRequest.newBuilder().setAccess(access)
                .setStudyVersion(access.getExpected().getStudyVersion())
                .setEvidenceVersion(projection.get("evidenceVersion").longValue()).build();
        var cut = JSON.createObjectNode();
        cut.putObject("key").put("studyId", access.getStudyId()).put("studyVersion", key.getStudyVersion())
                .put("evidenceVersion", key.getEvidenceVersion());
        // The only supported catalog entry is the synthetic Quito cafeteria. No focus is inferred from prose.
        cut.putObject("context").put("objective", study.getObjective()).putNull("focus")
                .put("activity", "cafeteria").put("area", study.getCoverage()).put("coverage", "SYNTHETIC");
        cut.set("observations", projection.get("observations"));
        return reply(key, client().assess(AssessRequest.newBuilder().setAccess(access)
                .setCutJson(JSON.writeValueAsString(cut)).build()));
    }

    @GetMapping
    ResponseEntity<String> read(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                HttpServletRequest request) {
        var key = GapCommands.read(access(actor, studyId), request);
        pilot(key.getAccess());
        return reply(key, client().getPlan(key));
    }

    @PostMapping(path = "/decisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> decide(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  HttpServletRequest request) {
        var access = GapCommands.write(access(actor, studyId), request);
        var decision = GapCommands.decision(access, GapCommands.body(request));
        pilot(access);
        if (projection(access).get("evidenceVersion").longValue() != decision.getPlan().getEvidenceVersion()) {
            throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        // MS-08 verifies the expected plan revision and transition under the study lock.
        return reply(decision.getPlan(), client().decide(decision));
    }

    private Study pilot(StudyAccess access) {
        var deadline = Deadline.after(5, TimeUnit.SECONDS);
        var list = studies.withDeadline(deadline);
        int offset = 0;
        while (!deadline.isExpired()) {
            var page = list.listStudies(ListStudiesRequest.newBuilder().setActor(access.getActor()).setOffset(offset).build());
            for (var row : page.getStudiesList()) {
                if (!row.getId().equals(access.getStudyId())) continue;
                if (!row.getOwnerAccountId().equals(access.getActor().getAccountId())) {
                    throw Status.NOT_FOUND.asRuntimeException();
                }
                if (!"Draft".equals(row.getState()) || !row.getSynthetic() || row.getGeographicVersion() != 1
                        || !"synthetic:quito-pilot".equals(row.getGeographicReference())
                        || row.getObjective().isBlank() || row.getCoverage().isBlank()
                        || access.hasExpected() && (!row.getGeographicReference().equals(access.getExpected().getScopeReference())
                        || row.getGeographicVersion() != access.getExpected().getScopeVersion())) {
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
                }
                return row;
            }
            if (!page.getHasMore()) throw Status.NOT_FOUND.asRuntimeException();
            if (page.getStudiesCount() == 0) throw Status.UNAVAILABLE.asRuntimeException();
            offset = Math.addExact(offset, page.getStudiesCount());
        }
        throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    }

    private JsonNode projection(StudyAccess access) {
        var revision = access.getExpected();
        var result = evidence.withDeadlineAfter(8, TimeUnit.SECONDS).execute(EvidenceRequest.newBuilder()
                .setStudyId(access.getStudyId()).setActor(access.getActor()).setAction(Action.ANALYSIS_EVIDENCE)
                .setExpected(EvidenceStudyRevision.newBuilder().setStudyVersion(revision.getStudyVersion())
                        .setControlEpoch(revision.getControlEpoch()).setScopeReference(revision.getScopeReference())
                        .setScopeVersion(revision.getScopeVersion())).build());
        if (result.getHttpStatus() != 200) {
            throw switch (result.getHttpStatus()) {
                case 403, 404 -> Status.NOT_FOUND.asRuntimeException();
                case 409 -> Status.FAILED_PRECONDITION.asRuntimeException();
                case 429 -> Status.RESOURCE_EXHAUSTED.asRuntimeException();
                default -> Status.UNAVAILABLE.asRuntimeException();
            };
        }
        try {
            var data = JSON.readTree(result.getJsonBody().toByteArray());
            GapCommands.version(data, "evidenceVersion", 0);
            if (!data.path("observations").isArray() || data.size() != 2 || data.get("observations").size() > 1000) {
                throw new IllegalArgumentException();
            }
            for (var item : data.get("observations")) {
                if (!access.getStudyId().equals(item.path("studyId").stringValue())
                        || !item.path("accepted").isBoolean() || !item.path("accepted").booleanValue()) {
                    throw new IllegalArgumentException();
                }
            }
            return data;
        } catch (JacksonException | IllegalArgumentException error) {
            throw Status.UNAVAILABLE.asRuntimeException();
        }
    }

    private GapAnalysisBlockingStub client() {
        return analysis.withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static ResponseEntity<String> reply(PlanRequest request, PlanReply result) {
        try {
            var plan = JSON.readTree(result.getPlanJson());
            var key = plan.path("cut").path("key");
            if (!request.getAccess().getStudyId().equals(key.path("studyId").stringValue())
                    || request.getStudyVersion() != GapCommands.version(key, "studyVersion", 1)
                    || request.getEvidenceVersion() != GapCommands.version(key, "evidenceVersion", 0)
                    || !plan.path("superseded").isBoolean() || !plan.path("recommendations").isArray()) {
                throw new IllegalArgumentException();
            }
            GapCommands.version(plan, "revision", 1);
            var envelope = JSON.createObjectNode();
            envelope.set("plan", plan);
            if (!result.getSuggestedSurveyJson().isEmpty()) {
                var suggestion = JSON.readTree(result.getSuggestedSurveyJson());
                if (!suggestion.isObject() || plan.get("superseded").booleanValue()) throw new IllegalArgumentException();
                envelope.set("suggestedSurvey", suggestion);
            }
            return json(JSON.writeValueAsString(envelope));
        } catch (JacksonException | IllegalArgumentException error) {
            throw Status.UNAVAILABLE.asRuntimeException();
        }
    }

    @ExceptionHandler({IllegalArgumentException.class, JacksonException.class})
    ResponseEntity<?> invalid(RuntimeException error) {
        return ResponseEntity.status(error instanceof GapCommands.TooLarge ? 413 : 400)
                .cacheControl(CacheControl.noStore()).body(Map.of("code", "INVALID_REQUEST"));
    }
}
