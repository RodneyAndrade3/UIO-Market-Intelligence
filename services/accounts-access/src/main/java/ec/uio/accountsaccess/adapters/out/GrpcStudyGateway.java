package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.application.ListStudiesGateway;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.CreateStudyRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc;
import ec.uio.contracts.studies.v1.StudyInput;
import io.grpc.ManagedChannel;
import java.util.concurrent.TimeUnit;

public final class GrpcStudyGateway implements CreateStudyGateway, ListStudiesGateway {
    private final ManagedChannel channel;
    public GrpcStudyGateway(ManagedChannel channel) { this.channel = channel; }
    private Actor identity(Account actor, String correlationId) {
        return Actor.newBuilder()
                .setAccountId(actor.id().toString()).setIssuer(actor.identity().issuer()).setSubject(actor.identity().subject().toString())
                .setActive(actor.active()).setVerified(actor.emailVerified())
                .addAllRoles(actor.roles().stream().map(Enum::name).toList()).setCorrelationId(correlationId).build();
    }

    @Override public Page list(Account actor, int offset) {
        var request = ListStudiesRequest.newBuilder().setActor(identity(actor, java.util.UUID.randomUUID().toString()))
                .setOffset(offset).build();
        var reply = StudiesGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS).listStudies(request);
        return new Page(reply.getStudiesList().stream().map(GrpcStudyGateway::map).toList(), reply.getHasMore());
    }

    @Override public Result create(Account actor, String key, Input input, String correlationId) {
        var request = CreateStudyRequest.newBuilder().setIdempotencyKey(key).setActor(identity(actor, correlationId))
                .setInput(StudyInput.newBuilder().setBusinessIdea(input.businessIdea()).setObjective(input.objective())
                        .setGeographicReference(input.geographicReference()).setGeographicVersion(input.geographicVersion())
                        .setProposedAudience(input.proposedAudience() == null ? "" : input.proposedAudience())).build();
        var result = StudiesGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS).createStudy(request);
        return new Result(map(result.getStudy()), result.getReplayed());
    }

    private static Study map(ec.uio.contracts.studies.v1.Study study) {
        return new Study(study.getId(), study.getOwnerAccountId(), study.getState(), study.getBusinessIdea(),
                study.getObjective(), study.getGeographicReference(), study.getGeographicVersion(), study.getCoverage(),
                study.getGeographicStatus(), study.getSynthetic(), study.getProposedAudience(), study.getAudienceStatus(),
                study.getCreatedAt());
    }
}
