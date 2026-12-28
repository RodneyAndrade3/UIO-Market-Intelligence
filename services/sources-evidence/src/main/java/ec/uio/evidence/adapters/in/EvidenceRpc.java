package ec.uio.evidence.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.EvidenceResponse;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc;
import ec.uio.evidence.application.EvidenceService;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.Records.Decision;
import ec.uio.evidence.domain.Records.Fence;
import ec.uio.evidence.domain.Records.PublicationState;
import ec.uio.evidence.domain.Records.Rights;
import ec.uio.evidence.domain.Records.SourceDetails;
import io.grpc.stub.StreamObserver;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

public final class EvidenceRpc extends SourcesEvidenceGrpc.SourcesEvidenceImplBase {
    private final EvidenceService service;
    private final JsonMapper json;

    public EvidenceRpc(EvidenceService service, JsonMapper json) {
        this.service = service;
        this.json = json;
    }

    @Override
    public void execute(EvidenceRequest request, StreamObserver<EvidenceResponse> observer) {
        EvidenceResponse result;
        try {
            result = handle(request);
        } catch (EvidenceProblem error) {
            int status = switch (error.kind()) {
                case INVALID -> 400;
                case NOT_FOUND -> 404;
                case DENIED -> 403;
                case CONFLICT -> 409;
                case TOO_LARGE -> 413;
                case UNAVAILABLE -> 503;
            };
            result = reply(status, Map.of("code", error.kind().name(), "message", error.getMessage()));
        } catch (JacksonException | IllegalArgumentException error) {
            result = reply(400, Map.of("code", "INVALID", "message", "Invalid evidence request"));
        }
        observer.onNext(result);
        observer.onCompleted();
    }

    static Actor actor(ec.uio.contracts.studies.v1.Actor input) {
        if (!input.getActive() || !input.getVerified()) {
            throw EvidenceProblem.hidden();
        }
        return new Actor(uuid(input.getAccountId()), input.getIssuer(), uuid(input.getSubject()),
                Set.copyOf(input.getRolesList()), input.getCorrelationId());
    }

    private EvidenceResponse handle(EvidenceRequest request) {
        var revision = request.getExpected();
        Fence expected = request.hasExpected() ? new Fence(revision.getStudyVersion(), revision.getControlEpoch(),
                revision.getScopeReference(), revision.getScopeVersion()) : null;
        Access access = new Access(actor(request.getActor()), uuid(request.getStudyId()), expected);
        if (request.getAction() == ec.uio.contracts.evidence.v1.Action.ANALYSIS_EVIDENCE) {
            if (!request.getResourceId().isEmpty() || !request.getSourceId().isEmpty()
                    || !request.getEvidenceType().isEmpty() || !request.getJsonBody().isEmpty()
                    || !request.getCsv().isEmpty()) {
                throw EvidenceProblem.invalid("Unexpected analysis input");
            }
            return reply(200, service.analysisEvidence(access));
        }
        UUID id = uuid(request.getResourceId());
        return switch (request.getAction()) {
            case REGISTER_SOURCE -> {
                Register body = body(request, Register.class);
                yield reply(200, service.register(access, id, body.details(), body.rights()));
            }
            case CHANGE_RIGHTS -> {
                ChangeRights body = body(request, ChangeRights.class);
                yield reply(200, service.rights(access, id, body.expectedVersion(), body.rights()));
            }
            case ENTER -> {
                Manual body = body(request, Manual.class);
                yield reply(200, service.enter(access, id, body.sourceId(), body.value()));
            }
            case LIST_ITEMS -> reply(200, service.list(access));
            case READ -> reply(200, service.read(access, id));
            case REVIEW -> {
                Review body = body(request, Review.class);
                yield reply(200, service.review(access, id, body.expectedVersion(), body.decision(), body.reason(),
                        body.correction()));
            }
            case PREPARE_IMPORT -> reply(200, service.prepare(access, id, uuid(request.getSourceId()),
                    EvidenceValue.Type.valueOf(request.getEvidenceType()), request.getCsv().toByteArray()));
            case READ_IMPORT -> reply(200, service.readBatch(access, id));
            case CONFIRM_IMPORT -> reply(200, service.confirmImport(access, id, body(request, Confirm.class).confirmed()));
            case QUEUE_PUBLICATION -> {
                Publish body = body(request, Publish.class);
                var publication = service.requestPublication(access, id, body.targetId(), body.importBatch());
                yield reply(publication.state() == PublicationState.PENDING ? 202 : 200, publication);
            }
            case RETRY_PUBLICATION -> {
                var publication = service.retryPublication(access, id);
                yield reply(publication.state() == PublicationState.PENDING ? 202 : 200, publication);
            }
            case READ_PUBLICATION -> reply(200, service.readPublication(access, id));
            default -> throw EvidenceProblem.invalid("Unknown evidence action");
        };
    }

    private <T> T body(EvidenceRequest request, Class<T> type) {
        if (request.getJsonBody().size() > 32 * 1024) {
            throw new EvidenceProblem(EvidenceProblem.Kind.TOO_LARGE, "JSON body too large");
        }
        T value = json.readValue(request.getJsonBody().toByteArray(), type);
        if (value == null) {
            throw EvidenceProblem.invalid("JSON object is required");
        }
        return value;
    }

    static UUID uuid(String input) {
        UUID id = UUID.fromString(input);
        if (!id.toString().equalsIgnoreCase(input)) {
            throw EvidenceProblem.invalid("Invalid UUID");
        }
        return id;
    }

    private EvidenceResponse reply(int status, Object value) {
        return EvidenceResponse.newBuilder().setHttpStatus(status)
                .setJsonBody(ByteString.copyFrom(json.writeValueAsBytes(value))).build();
    }

    record Register(SourceDetails details, Rights rights) { }
    record ChangeRights(int expectedVersion, Rights rights) { }
    record Manual(UUID sourceId, EvidenceValue value) { }
    record Review(int expectedVersion, Decision decision, String reason, EvidenceValue correction) { }
    record Confirm(boolean confirmed) { }
    record Publish(UUID targetId, boolean importBatch) { }
}
