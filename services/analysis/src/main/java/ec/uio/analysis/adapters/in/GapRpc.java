package ec.uio.analysis.adapters.in;

import ec.uio.analysis.adapters.out.AnalysisJournal;
import ec.uio.analysis.adapters.out.StudyChecks;
import ec.uio.analysis.application.GapAssessments.PrivateResourceNotFound;
import ec.uio.analysis.domain.GapAssessment.Decision;
import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Reference;
import ec.uio.analysis.domain.StudyCut.Topic;
import ec.uio.analysis.domain.SurveySuggestion;
import ec.uio.contracts.analysis.v1.AssessRequest;
import ec.uio.contracts.analysis.v1.DecisionRequest;
import ec.uio.contracts.analysis.v1.GapAnalysisGrpc;
import ec.uio.contracts.analysis.v1.PlanReply;
import ec.uio.contracts.analysis.v1.PlanRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

public final class GapRpc extends GapAnalysisGrpc.GapAnalysisImplBase {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private final StudyChecks checks;
    private final AnalysisJournal journal;
    private final Clock clock;

    public GapRpc(StudyChecks checks, AnalysisJournal journal, Clock clock) {
        this.checks = checks;
        this.journal = journal;
        this.clock = clock;
    }

    @Override public void assess(AssessRequest request, StreamObserver<PlanReply> result) {
        respond(result, () -> {
            var auth = checks.resolve(request.getAccess(), true);
            StudyCut cut;
            try {
                cut = JSON.readValue(request.getCutJson(), StudyCut.class);
                if (cut == null) throw new IllegalArgumentException();
            } catch (JacksonException invalid) {
                throw new IllegalArgumentException("INVALID_CUT");
            }
            return reply(journal.assess(auth, cut));
        });
    }

    @Override public void getPlan(PlanRequest request, StreamObserver<PlanReply> result) {
        respond(result, () -> reply(journal.read(checks.resolve(request.getAccess(), false), key(request))));
    }

    @Override public void decide(DecisionRequest request, StreamObserver<PlanReply> result) {
        respond(result, () -> {
            var plan = request.getPlan();
            var auth = checks.resolve(plan.getAccess(), true);
            var state = switch (request.getAction()) {
                case EDIT -> State.PROPOSED;
                case ACCEPT -> State.ACCEPTED;
                case DISMISS -> State.DISMISSED;
                case START -> State.IN_PROGRESS;
                case COMPLETE -> State.COMPLETED;
                default -> throw new IllegalArgumentException("UNKNOWN_ACTION");
            };
            var text = request.getText().isBlank() ? null : request.getText();
            if (text != null && state != State.PROPOSED && state != State.COMPLETED) throw new IllegalArgumentException();
            if (request.getEvidenceId().isEmpty() && request.getEvidenceVersion() != 0) throw new IllegalArgumentException();
            Reference evidence = request.getEvidenceId().isEmpty() ? null :
                    new Reference(UUID.fromString(request.getEvidenceId()), request.getEvidenceVersion());
            var decision = new Decision(auth.owner(), clock.instant(), state, state == State.PROPOSED ? text : null,
                    evidence, state == State.COMPLETED ? text : null);
            return reply(journal.decide(auth, key(plan), request.getExpectedRevision(),
                    Topic.valueOf(request.getTopic()), decision));
        });
    }

    private static Key key(PlanRequest request) {
        return new Key(UUID.fromString(request.getAccess().getStudyId()), request.getStudyVersion(),
                request.getEvidenceVersion());
    }

    private static PlanReply reply(AnalysisJournal.Entry entry) {
        var builder = PlanReply.newBuilder().setPlanJson(JSON.writeValueAsString(entry.plan()));
        SurveySuggestion.from(entry.plan()).ifPresent(draft -> builder.setSuggestedSurveyJson(JSON.writeValueAsString(draft)));
        return builder.build();
    }

    static <T> void respond(StreamObserver<T> result, Supplier<T> work) {
        try {
            result.onNext(work.get());
            result.onCompleted();
        } catch (PrivateResourceNotFound hidden) {
            result.onError(Status.NOT_FOUND.asRuntimeException());
        } catch (IllegalArgumentException invalid) {
            result.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (IllegalStateException stale) {
            result.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        } catch (StatusRuntimeException unavailable) {
            var status = switch (unavailable.getStatus().getCode()) {
                case PERMISSION_DENIED, NOT_FOUND -> Status.NOT_FOUND;
                case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION;
                default -> Status.UNAVAILABLE;
            };
            result.onError(status.asRuntimeException());
        } catch (RuntimeException unavailable) {
            result.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
