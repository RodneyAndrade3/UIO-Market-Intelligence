package ec.uio.geography.adapters.in;

import static ec.uio.geography.adapters.in.GrpcGeographyRequests.access;
import static ec.uio.geography.adapters.in.GrpcGeographyRequests.reply;
import static ec.uio.geography.adapters.in.GrpcGeographyRequests.uuid;

import ec.uio.contracts.geography.v1.ApplyEstablishmentsRequest;
import ec.uio.contracts.geography.v1.EstablishmentPublicationGrpc;
import ec.uio.contracts.geography.v1.EstablishmentPublicationReceipt;
import ec.uio.contracts.geography.v1.EstablishmentResult;
import ec.uio.contracts.geography.v1.PublishedEstablishment;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Published;
import ec.uio.geography.domain.Geography.Rejection;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.time.format.DateTimeParseException;

final class EstablishmentGrpcService extends EstablishmentPublicationGrpc.EstablishmentPublicationImplBase {
    private final GeographyUseCases useCases;

    EstablishmentGrpcService(GeographyUseCases useCases) {
        this.useCases = useCases;
    }

    @Override
    public void applyEstablishments(ApplyEstablishmentsRequest request,
                                    StreamObserver<EstablishmentPublicationReceipt> observer) {
        reply(observer, () -> {
            if (request.getEstablishmentsCount() < 1 || request.getEstablishmentsCount() > 50) {
                throw new Rejection(Problem.INVALID, "INVALID_BATCH_SIZE");
            }
            var result = useCases.publish(access(request.getAccess()), uuid(request.getCommandId()),
                    request.getEstablishmentsList().stream().map(EstablishmentGrpcService::published).toList());
            return EstablishmentPublicationReceipt.newBuilder().setReceiptId(result.receiptId().toString())
                    .setCommandId(result.commandId().toString()).setStudyId(result.studyId().toString())
                    .setCommittedAt(result.committedAt().toString())
                    .addAllEstablishments(result.establishments().stream().map(item -> EstablishmentResult.newBuilder()
                            .setEvidenceId(item.evidenceId().toString()).setEvidenceVersion(item.evidenceVersion())
                            .setEstablishmentId(item.establishmentId().toString()).build()).toList()).build();
        });
    }

    private static Published published(PublishedEstablishment item) {
        if (item.hasLatitude() != item.hasLongitude()) {
            throw new Rejection(Problem.INVALID, "INVALID_WGS84_COORDINATES");
        }
        Instant observedAt;
        try {
            observedAt = Instant.parse(item.getObservedAt());
        } catch (DateTimeParseException error) {
            throw new Rejection(Problem.INVALID, "INVALID_OBSERVATION_TIME");
        }
        return new Published(uuid(item.getEvidenceId()), item.getEvidenceVersion(), uuid(item.getSourceId()),
                item.getSourceVersion(), item.getName(), item.getActivityCode(),
                item.hasLatitude() ? new Point(item.getLatitude(), item.getLongitude()) : null,
                observedAt, item.getAttribution());
    }
}
