package ec.uio.suppliers;

import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesReply;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.suppliers.adapters.out.StudyGate;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourceRightsTest {
    @Test
    void batchesAllSourcesAndDiscardsEarlierResultsIfTheLastBatchFails() throws Exception {
        var access = StudyAccess.newBuilder().setStudyId(UUID.randomUUID().toString())
                .setExpected(StudyRevision.newBuilder().setStudyVersion(1)).build();
        var ids = Stream.generate(UUID::randomUUID).limit(1001).toList();
        var calls = new ConcurrentLinkedQueue<VisibleSourcesRequest>();
        var fail = new AtomicBoolean();
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new SourceRightsGrpc.SourceRightsImplBase() {
                    @Override
                    public void visibleSources(VisibleSourcesRequest request,
                                               StreamObserver<VisibleSourcesReply> observer) {
                        calls.add(request);
                        if (fail.get() && request.getSourceIdsCount() == 1) {
                            observer.onError(Status.DEADLINE_EXCEEDED.withDescription("private").asRuntimeException());
                            return;
                        }
                        observer.onNext(VisibleSourcesReply.newBuilder()
                                .addAllVisibleSourceIds(request.getSourceIdsList()).build());
                        observer.onCompleted();
                    }
                }).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var gate = new StudyGate(channel, channel);
            assertThat(gate.visible(access, ids)).containsExactlyInAnyOrderElementsOf(ids);
            assertThat(calls).extracting(VisibleSourcesRequest::getSourceIdsCount).containsExactly(1000, 1);
            assertThat(calls).extracting(VisibleSourcesRequest::getAccess).containsOnly(access);
            fail.set(true);
            assertThatThrownBy(() -> gate.visible(access, ids)).isInstanceOfSatisfying(
                    StatusRuntimeException.class, error -> {
                        assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                        assertThat(error.getStatus().getDescription()).isEqualTo("SOURCE_RIGHTS_UNAVAILABLE");
                    });
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }
}
