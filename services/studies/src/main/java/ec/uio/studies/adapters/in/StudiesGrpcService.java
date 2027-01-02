package ec.uio.studies.adapters.in;

import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.StudyList;
import ec.uio.studies.domain.DraftStudy;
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
import ec.uio.studies.domain.StudyLocation;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.net.URI;
import java.util.UUID;
import org.springframework.dao.DataAccessException;

public final class StudiesGrpcService extends StudiesGrpc.StudiesImplBase {
    private final CreateStudy useCase;
    private final NotificationResults results;
    private final StudyStore store;
    public StudiesGrpcService(CreateStudy useCase, NotificationResults results, StudyStore store) {
        this.useCase = useCase;
        this.results = results;
        this.store = store;
    }

    private static boolean allowed(Actor actor) {
        return actor.getActive() && actor.getVerified() && actor.getRolesList().contains("STUDY_OWNER");
    }

    private static UUID owner(Actor actor) {
        uuid(actor.getSubject());
        uuid(actor.getCorrelationId());
        var issuer = URI.create(actor.getIssuer());
        if (!"https".equals(issuer.getScheme()) || issuer.getHost() == null) throw new IllegalArgumentException("INVALID_ACTOR");
        return uuid(actor.getAccountId());
    }

    @Override public void listStudies(ListStudiesRequest request, StreamObserver<StudyList> observer) {
        try {
            if (!allowed(request.getActor())) {
                observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
                return;
            }
            if (request.getOffset() < 0) throw new IllegalArgumentException();
            var rows = store.list(owner(request.getActor()), request.getOffset());
            observer.onNext(StudyList.newBuilder().setHasMore(rows.size() > 50)
                    .addAllStudies(rows.stream().limit(50).map(StudiesGrpcService::message).toList()).build());
            observer.onCompleted();
        } catch (IllegalArgumentException error) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (DataAccessException error) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }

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
            if (!allowed(actor)) {
                observer.onError(Status.PERMISSION_DENIED.withDescription("Study owner required").asRuntimeException()); return;
            }
            UUID owner = owner(actor);
            var input = request.getInput();
            StudyLocation location = null;
            if (input.hasLocation()) {
                var point = input.getLocation();
                if (!point.hasLatitude() || !point.hasLongitude()) throw new IllegalArgumentException("INVALID_STUDY_LOCATION");
                location = new StudyLocation(point.getLatitude(), point.getLongitude(), point.getRadiusM());
            }
            var result = useCase.create(new StudyCommand(owner, request.getIdempotencyKey(), input.getBusinessIdea(),
                    input.getObjective(), input.getGeographicReference(), input.getGeographicVersion(),
                    input.getProposedAudience(), uuid(actor.getCorrelationId()), location));
            observer.onNext(CreateStudyResponse.newBuilder().setReplayed(result.replayed())
                    .setStudy(message(result.study())).build());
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
    private static Study message(DraftStudy study) {
        return Study.newBuilder()
                    .setId(study.id().toString()).setOwnerAccountId(study.ownerAccountId().toString()).setState(study.state())
                    .setBusinessIdea(study.businessIdea()).setObjective(study.objective())
                    .setGeographicReference(study.geographicReference()).setGeographicVersion(study.geographicVersion())
                    .setCoverage(study.coverage()).setGeographicStatus(study.geographicStatus()).setSynthetic(study.synthetic())
                    .setProposedAudience(study.proposedAudience()).setAudienceStatus(study.audienceStatus())
                    .setCreatedAt(study.createdAt().toString()).build();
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
