package ec.uio.evidence;

import ec.uio.contracts.geography.v1.ApplyEstablishmentsRequest;
import ec.uio.contracts.geography.v1.EstablishmentPublicationGrpc;
import ec.uio.contracts.geography.v1.EstablishmentPublicationReceipt;
import ec.uio.contracts.geography.v1.EstablishmentResult;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.evidence.adapters.out.EstablishmentDestination;
import ec.uio.evidence.adapters.out.StudyContract;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.application.StudyAuthorization.Operation;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.EvidenceValue.Establishment;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.Evidence;
import ec.uio.evidence.domain.Records.Fence;
import ec.uio.evidence.domain.Records.Method;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationRow;
import ec.uio.evidence.domain.Records.Review;
import ec.uio.evidence.domain.Records.Rights;
import ec.uio.evidence.domain.Records.Source;
import ec.uio.evidence.domain.Records.SourceDetails;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class OwnerContractsTest {
    @Test
    void grpcContractsCarryActorFenceAndVersionsAndRetryTheSameCommand() throws Exception {
        UUID study = randomUUID();
        UUID commandId = randomUUID();
        UUID receiptId = randomUUID();
        UUID establishmentId = randomUUID();
        var actor = new Actor(randomUUID(), "https://synthetic.invalid", randomUUID(),
                Set.of("STUDY_OWNER"), "synthetic-correlation");
        var fence = new Fence(5, 2, "synthetic-scope", 1);
        var scopeRequests = new AtomicReference<ResolveStudyScopeRequest>();
        var firstAttempt = new AtomicReference<ApplyEstablishmentsRequest>();
        var secondAttempt = new AtomicReference<ApplyEstablishmentsRequest>();
        var ownerError = new AtomicReference<Status>();
        var clock = Instant.parse("2026-12-06T12:00:00Z");

        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new StudyAuthorizationGrpc.StudyAuthorizationImplBase() {
                    @Override
                    public void resolveStudyScope(ResolveStudyScopeRequest request,
                                                  StreamObserver<AuthorizedStudyScope> observer) {
                        scopeRequests.set(request);
                        observer.onNext(AuthorizedStudyScope.newBuilder().setStudyId(request.getAccess().getStudyId())
                                .setOwnerAccountId(actor.accountId().toString())
                                .setRevision(request.getAccess().getExpected()).setActivityCode("cafeteria")
                                .setCenterLatitude(-0.2202).setCenterLongitude(-78.5123).setMaxRadiusM(500).build());
                        observer.onCompleted();
                    }
                })
                .addService(new EstablishmentPublicationGrpc.EstablishmentPublicationImplBase() {
                    @Override
                    public void applyEstablishments(ApplyEstablishmentsRequest request,
                                                    StreamObserver<EstablishmentPublicationReceipt> observer) {
                        if (ownerError.get() != null) {
                            observer.onError(ownerError.get().asRuntimeException());
                            return;
                        }
                        if (firstAttempt.compareAndSet(null, request)) {
                            observer.onError(Status.UNAVAILABLE.asRuntimeException());
                            return;
                        }
                        secondAttempt.set(request);
                        var row = request.getEstablishments(0);
                        observer.onNext(EstablishmentPublicationReceipt.newBuilder().setCommandId(commandId.toString())
                                .setStudyId(study.toString()).setReceiptId(receiptId.toString())
                                .setCommittedAt(clock.toString()).addEstablishments(EstablishmentResult.newBuilder()
                                        .setEvidenceId(row.getEvidenceId()).setEvidenceVersion(row.getEvidenceVersion())
                                        .setEstablishmentId(establishmentId.toString())).build());
                        observer.onCompleted();
                    }
                }).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var resolved = new StudyContract(channel).resolve(new Access(actor, study, fence), Operation.WRITE);
            assertEquals(study, resolved.studyId());
            assertEquals(actor.accountId(), resolved.owner());
            assertEquals(fence, resolved.revision());
            assertEquals(500, resolved.area().radiusMeters());
            assertEquals(StudyOperation.EVIDENCE_WRITE, scopeRequests.get().getOperation());
            LocalDate observed = LocalDate.parse("2026-12-06");
            var source = new Source(randomUUID(), study, 3, new SourceDetails("synthetic://receipt", Method.MANUAL,
                    "Quito", "Synthetic", "Synthetic owner", observed, observed),
                    new Rights(true, true, true, false, "synthetic", null, false), actor.accountId(), clock);
            var value = new EvidenceValue(new Establishment("Synthetic café", "cafeteria", "Quito", null, null),
                    null, null);
            var item = new Evidence(randomUUID(), study, source.id(), 3, null, 2, Review.VERIFIED, value,
                    observed, actor.accountId(), clock, "Verified");
            var command = new Publication(commandId, study, item.id(), Type.ESTABLISHMENT, fence, actor.accountId(),
                    clock, List.of(new PublicationRow(item, source, 4)), null, null);
            var destination = new EstablishmentDestination(channel);
            assertInstanceOf(Destination.Pending.class, destination.apply(command, actor));
            var receipt = assertInstanceOf(Destination.Applied.class, destination.apply(command, actor)).receipt();
            assertEquals(receiptId, command.confirm(receipt).receipt().receiptId());
            assertEquals(establishmentId, receipt.items().getFirst().ownerRecordId());
            assertEquals(firstAttempt.get(), secondAttempt.get());
            assertEquals(scopeRequests.get().getAccess(), secondAttempt.get().getAccess());
            var published = secondAttempt.get().getEstablishments(0);
            assertNotNull(published);
            assertEquals(item.id().toString(), published.getEvidenceId());
            assertEquals(2, published.getEvidenceVersion());
            assertEquals(3, published.getSourceVersion());
            assertEquals("Synthetic owner", published.getAttribution());
            assertFalse(published.hasLatitude());
            assertFalse(published.hasLongitude());
            ownerError.set(Status.INVALID_ARGUMENT.withDescription("INVALID_ESTABLISHMENT_FIELDS"));
            assertEquals(new Destination.Rejected("INVALID_ESTABLISHMENT_FIELDS"), destination.apply(command, actor));
            ownerError.set(Status.INVALID_ARGUMENT.withDescription("INVALID_STUDY_ACCESS"));
            assertInstanceOf(Destination.Pending.class, destination.apply(command, actor));
            ownerError.set(Status.ALREADY_EXISTS.withDescription("EVIDENCE_REVISION_CONFLICT"));
            assertInstanceOf(Destination.Pending.class, destination.apply(command, actor));
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }
}
