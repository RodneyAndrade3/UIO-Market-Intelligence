package ec.uio.prices;

import ec.uio.prices.adapters.out.StudyContracts;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OwnerAreaTest {
    @Test
    void privateReadRequiresTheSupportedAreaRevisionAndRadius() throws Exception {
        var account = UUID.randomUUID().toString();
        var study = UUID.randomUUID().toString();
        var access = StudyAccess.newBuilder().setStudyId(study).setActor(Actor.newBuilder().setAccountId(account)).build();
        var revision = StudyRevision.newBuilder().setStudyVersion(1).setControlEpoch(1)
                .setScopeReference("owner:quito").setScopeVersion(1).build();
        var area = AuthorizedStudyScope.newBuilder().setStudyId(study).setOwnerAccountId(account).setState("Draft")
                .setSynthetic(false).setRevision(revision).setActivityCode("cafeteria").setMaxRadiusM(500).build();
        var reply = new AtomicReference<>(area);
        var rpc = new StudyAuthorizationGrpc.StudyAuthorizationImplBase() {
            @Override public void resolveStudyScope(ResolveStudyScopeRequest request,
                    StreamObserver<AuthorizedStudyScope> observer) {
                observer.onNext(reply.get());
                observer.onCompleted();
            }
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(rpc).build().start();
        try {
            var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            try {
                var gate = new StudyContracts(channel, channel, channel);
                var read = StudyOperation.PRICE_READ;
                assertThat(gate.authorize(access, read).getExpected()).isEqualTo(revision);
                for (var invalid : java.util.List.of(
                        area.toBuilder().setRevision(revision.toBuilder().setScopeReference("other")).build(),
                        area.toBuilder().setRevision(revision.toBuilder().setScopeVersion(2)).build(),
                        area.toBuilder().setActivityCode("other").build(),
                        area.toBuilder().setMaxRadiusM(99).build(),
                        area.toBuilder().setMaxRadiusM(3001).build())) {
                    reply.set(invalid);
                    assertThatThrownBy(() -> gate.authorize(access, read))
                            .isInstanceOfSatisfying(StatusRuntimeException.class,
                                    e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION));
                }
            } finally {
                channel.shutdownNow();
            }
        } finally {
            server.shutdownNow();
        }
    }
}
