package ec.uio.geography.adapters.in;

import static ec.uio.geography.adapters.in.GrpcGeographyRequests.access;
import static ec.uio.geography.adapters.in.GrpcGeographyRequests.point;
import static ec.uio.geography.adapters.in.GrpcGeographyRequests.reply;
import static ec.uio.geography.adapters.in.GrpcGeographyRequests.uuid;

import ec.uio.contracts.geography.v1.AddManualRequest;
import ec.uio.contracts.geography.v1.DiscoverRequest;
import ec.uio.contracts.geography.v1.GeographyGrpc;
import ec.uio.contracts.geography.v1.GeographyRepresentation;
import ec.uio.contracts.geography.v1.GeographyResourceRequest;
import ec.uio.contracts.geography.v1.ReviewRequest;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.geography.adapters.out.GrpcStudyAuthorizer;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.domain.Geography.Decision;
import ec.uio.geography.domain.Geography.Manual;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Rejection;
import ec.uio.geography.domain.Geography.Review;
import io.grpc.stub.StreamObserver;
import tools.jackson.databind.ObjectMapper;

final class GeographyGrpcService extends GeographyGrpc.GeographyImplBase {
    private final GeographyUseCases useCases;
    private final ObjectMapper json;

    GeographyGrpcService(GeographyUseCases useCases, ObjectMapper json) {
        this.useCases = useCases;
        this.json = json;
    }

    @Override
    public void listEstablishments(StudyAccess request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> envelope(useCases.listEstablishments(access(request)), false));
    }

    @Override
    public void getScope(StudyAccess request, StreamObserver<AuthorizedStudyScope> observer) {
        reply(observer, () -> GrpcStudyAuthorizer.scopeMessage(useCases.scope(access(request))));
    }

    @Override
    public void discover(DiscoverRequest request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> {
            var result = useCases.discover(access(request.getAccess()), request.getIdempotencyKey(),
                    new Query(point(request.getCenter()), request.getRadiusM(), request.getActivityCode()));
            return envelope(result.value(), result.replayed());
        });
    }

    @Override
    public void getDiscovery(GeographyResourceRequest request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> envelope(useCases.getDiscovery(access(request.getAccess()),
                uuid(request.getResourceId())), false));
    }

    @Override
    public void getEstablishment(GeographyResourceRequest request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> envelope(useCases.getEstablishment(access(request.getAccess()),
                uuid(request.getResourceId())), false));
    }

    @Override
    public void review(ReviewRequest request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> {
            Decision decision;
            try {
                decision = Decision.valueOf(request.getDecision());
            } catch (IllegalArgumentException error) {
                throw new Rejection(Problem.INVALID, "INVALID_REVIEW");
            }
            var update = new Review(request.getExpectedVersion(), decision, request.getReason(),
                    request.getCorrectedName().isEmpty() ? null : request.getCorrectedName(),
                    request.hasCorrectedPosition() ? point(request.getCorrectedPosition()) : null);
            var result = useCases.review(access(request.getAccess()), uuid(request.getEstablishmentId()),
                    request.getIdempotencyKey(), update);
            return envelope(result.value(), result.replayed());
        });
    }

    @Override
    public void addManual(AddManualRequest request, StreamObserver<GeographyRepresentation> observer) {
        reply(observer, () -> {
            var result = useCases.addManual(access(request.getAccess()), request.getIdempotencyKey(),
                    new Manual(request.getName(), request.getActivityCode(),
                            request.hasPosition() ? point(request.getPosition()) : null, request.getSourceReference()));
            return envelope(result.value(), result.replayed());
        });
    }

    private GeographyRepresentation envelope(Object value, boolean replayed) {
        return GeographyRepresentation.newBuilder().setJson(json.writeValueAsString(value)).setReplayed(replayed).build();
    }
}
