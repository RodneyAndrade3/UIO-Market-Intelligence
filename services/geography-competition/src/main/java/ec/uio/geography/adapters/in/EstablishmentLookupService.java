package ec.uio.geography.adapters.in;

import ec.uio.contracts.geography.v1.EstablishmentLookupGrpc;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsReply;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsRequest;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Rejection;
import io.grpc.stub.StreamObserver;
import java.util.UUID;

final class EstablishmentLookupService extends EstablishmentLookupGrpc.EstablishmentLookupImplBase {
    private final GeographyUseCases geography;

    EstablishmentLookupService(GeographyUseCases geography) {
        this.geography = geography;
    }

    @Override
    public void validateEstablishments(ValidateEstablishmentsRequest request,
                                       StreamObserver<ValidateEstablishmentsReply> observer) {
        GrpcGeographyRequests.reply(observer, () -> {
            if (request.getEstablishmentIdsCount() < 1 || request.getEstablishmentIdsCount() > 1000) {
                throw new Rejection(Problem.INVALID, "INVALID_BATCH_SIZE");
            }
            var active = geography.activeEstablishments(GrpcGeographyRequests.access(request.getAccess()),
                    request.getEstablishmentIdsList().stream().map(GrpcGeographyRequests::uuid).distinct().toList());
            return ValidateEstablishmentsReply.newBuilder().addAllActiveIds(active.stream().map(UUID::toString).toList())
                    .build();
        });
    }
}
