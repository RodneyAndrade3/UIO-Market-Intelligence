package ec.uio.evidence.adapters.in;

import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesReply;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.evidence.application.EvidenceService;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.Records.Fence;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.UUID;

public final class SourceRightsRpc extends SourceRightsGrpc.SourceRightsImplBase {
    private final EvidenceService service;

    public SourceRightsRpc(EvidenceService service) {
        this.service = service;
    }

    @Override
    public void visibleSources(VisibleSourcesRequest request, StreamObserver<VisibleSourcesReply> observer) {
        try {
            var input = request.getAccess();
            var revision = input.getExpected();
            var expected = input.hasExpected() ? new Fence(revision.getStudyVersion(), revision.getControlEpoch(),
                    revision.getScopeReference(), revision.getScopeVersion()) : null;
            var access = new Access(EvidenceRpc.actor(input.getActor()), EvidenceRpc.uuid(input.getStudyId()), expected);
            var ids = request.getSourceIdsList().stream().map(EvidenceRpc::uuid).toList();
            var visible = service.visibleSources(access, ids);
            observer.onNext(VisibleSourcesReply.newBuilder()
                    .addAllVisibleSourceIds(visible.stream().map(UUID::toString).toList()).build());
            observer.onCompleted();
        } catch (EvidenceProblem error) {
            var status = switch (error.kind()) {
                case INVALID, TOO_LARGE -> Status.INVALID_ARGUMENT;
                case NOT_FOUND, DENIED -> Status.NOT_FOUND;
                case CONFLICT -> Status.FAILED_PRECONDITION;
                case UNAVAILABLE -> Status.UNAVAILABLE;
            };
            observer.onError(status.asRuntimeException());
        } catch (IllegalArgumentException invalid) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (RuntimeException unavailable) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
