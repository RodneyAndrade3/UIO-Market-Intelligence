package ec.uio.studies.adapters.in;

import ec.uio.contracts.studies.v1.CreateStudyRequest;
import ec.uio.contracts.studies.v1.CreateStudyResponse;
import ec.uio.contracts.studies.v1.StudiesGrpc;
import ec.uio.contracts.studies.v1.Study;
import ec.uio.contracts.studies.v1.NotificationOutcome;
import ec.uio.contracts.studies.v1.RecordNotificationOutcomeResponse;
import ec.uio.studies.application.NotificationResult;
import ec.uio.studies.application.NotificationResults;
import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.application.StudyStore;
import ec.uio.studies.domain.StudyCommand;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.net.URI;
import java.util.UUID;
import org.springframework.dao.DataAccessException;

public final class StudiesGrpcService extends StudiesGrpc.StudiesImplBase {
    private final CreateStudy useCase;
    private final NotificationResults results;
    public StudiesGrpcService(CreateStudy useCase) { this(useCase, null); }
    public StudiesGrpcService(CreateStudy useCase, NotificationResults results) { this.useCase = useCase; this.results = results; }
    @Override public void recordNotificationOutcome(NotificationOutcome request,
                                                    StreamObserver<RecordNotificationOutcomeResponse> observer) {
        try {
            boolean replayed = results.record(new NotificationResult(request.getSchemaVersion(), request.getEnvironment(),
                    request.getCommandId(), request.getEventId(), request.getCorrelationId(), request.getExecutionId(),
                    request.getNotificationId(), request.getStatus(), request.getCompletedAt()));
            observer.onNext(RecordNotificationOutcomeResponse.newBuilder().setReplayed(replayed).build());
            observer.onCompleted();
        } catch (IllegalArgumentException error) {
            observer.onError(Status.FAILED_PRECONDITION.withDescription("OUTCOME_REJECTED").asRuntimeException());
        } catch (RuntimeException error) {
            observer.onError(Status.UNAVAILABLE.withDescription("OUTCOME_STORAGE_UNAVAILABLE").asRuntimeException());
        }
    }
    @Override public void createStudy(CreateStudyRequest request, StreamObserver<CreateStudyResponse> observer) {
        try {
            var actor = request.getActor();
            if (!actor.getActive() || !actor.getVerified() || !actor.getRolesList().contains("STUDY_OWNER")) {
                observer.onError(Status.PERMISSION_DENIED.withDescription("Study owner required").asRuntimeException()); return;
            }
            UUID owner = uuid(actor.getAccountId());
            uuid(actor.getSubject());
            var issuer = URI.create(actor.getIssuer());
            if (!"https".equals(issuer.getScheme()) || issuer.getHost() == null) throw new IllegalArgumentException("INVALID_ACTOR");
            var input = request.getInput();
            var result = useCase.create(new StudyCommand(owner, request.getIdempotencyKey(), input.getBusinessIdea(),
                    input.getObjective(), input.getGeographicReference(), input.getGeographicVersion(),
                    input.getProposedAudience(), uuid(actor.getCorrelationId())));
            var study = result.study();
            observer.onNext(CreateStudyResponse.newBuilder().setReplayed(result.replayed()).setStudy(Study.newBuilder()
                    .setId(study.id().toString()).setOwnerAccountId(study.ownerAccountId().toString()).setState(study.state())
                    .setBusinessIdea(study.businessIdea()).setObjective(study.objective())
                    .setGeographicReference(study.geographicReference()).setGeographicVersion(study.geographicVersion())
                    .setCoverage(study.coverage()).setGeographicStatus(study.geographicStatus()).setSynthetic(study.synthetic())
                    .setProposedAudience(study.proposedAudience()).setAudienceStatus(study.audienceStatus())
                    .setCreatedAt(study.createdAt().toString())).build());
            observer.onCompleted();
        } catch (StudyStore.IdempotencyConflict error) {
            observer.onError(Status.ALREADY_EXISTS.withDescription("IDEMPOTENCY_CONFLICT").asRuntimeException());
        } catch (IllegalArgumentException error) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(safeCode(error)).asRuntimeException());
        } catch (DataAccessException error) {
            observer.onError(Status.UNAVAILABLE.withDescription("STUDY_STORAGE_UNAVAILABLE").asRuntimeException());
        } catch (RuntimeException error) {
            observer.onError(Status.INTERNAL.withDescription("STUDY_CREATION_FAILED").asRuntimeException());
        }
    }
    private static UUID uuid(String value) {
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw new IllegalArgumentException("INVALID_ACTOR");
        return parsed;
    }
    private static String safeCode(IllegalArgumentException error) {
        String code = error.getMessage();
        return code != null && code.matches("[A-Z_]{1,64}") ? code : "INVALID_REQUEST";
    }
}
