package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.adapters.out.GrpcStudyGateway;
import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.application.ListStudiesGateway;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.contracts.studies.v1.CreateStudyRequest;
import ec.uio.contracts.studies.v1.CreateStudyResponse;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc;
import ec.uio.contracts.studies.v1.Study;
import ec.uio.contracts.studies.v1.StudyList;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class StudiesListingTest {
    private final ExternalIdentity identity = new ExternalIdentity("https://issuer.example.test", UUID.randomUUID());
    private final Account owner = new Account(UUID.randomUUID(), identity, true, true, Set.of(Account.Role.STUDY_OWNER));

    @Test void invalidOffsetOrIneligibleAccountNeverInvokesTheGateway() {
        var gateway = mock(ListStudiesGateway.class);
        var controller = new StudiesController(mock(CreateStudyGateway.class), gateway);
        var disabled = new Account(owner.id(), identity, false, true, owner.roles());
        var admin = new Account(UUID.randomUUID(), identity, true, true, Set.of(Account.Role.ADMIN));
        assertThat(controller.list(disabled, 0).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.list(admin, 0).getBody()).isEqualTo(Map.of("code", "STUDY_OWNER_REQUIRED"));
        var badOffset = controller.list(owner, -1);
        assertThat(badOffset.getStatusCode().value()).isEqualTo(400);
        assertThat(badOffset.getBody()).isEqualTo(Map.of("code", "INVALID_OFFSET"));
        verifyNoInteractions(gateway);
    }

    @Test void listingAndCreationShareTheSameStudyMappingAndCallerIdentity() throws Exception {
        var study = Study.newBuilder().setId(UUID.randomUUID().toString()).setOwnerAccountId(owner.id().toString())
                .setState("Draft").setBusinessIdea("Coffee").setObjective("Compare prices")
                .setGeographicReference("scope-1").setGeographicVersion(2).setSynthetic(true).build();
        var service = new StudiesGrpc.StudiesImplBase() {
            private volatile ListStudiesRequest listing;
            private volatile CreateStudyRequest creation;

            @Override public void listStudies(ListStudiesRequest request, StreamObserver<StudyList> reply) {
                listing = request;
                reply.onNext(StudyList.newBuilder().addStudies(study).setHasMore(true).build());
                reply.onCompleted();
            }

            @Override public void createStudy(CreateStudyRequest request, StreamObserver<CreateStudyResponse> reply) {
                creation = request;
                reply.onNext(CreateStudyResponse.newBuilder().setStudy(study).setReplayed(true).build());
                reply.onCompleted();
            }
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(service).build().start();
        try {
            var channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            try {
                var gateway = new GrpcStudyGateway(channel);
                var listing = new StudiesController(gateway, gateway).list(owner, 20);
                assertThat(listing.getHeaders().getCacheControl()).isEqualTo("no-store");
                var page = (ListStudiesGateway.Page) listing.getBody();
                assertThat(page.hasMore()).isTrue();
                assertThat(service.listing.getOffset()).isEqualTo(20);
                var actor = service.listing.getActor();
                assertThat(actor.getAccountId()).isEqualTo(owner.id().toString());
                assertThat(actor.getSubject()).isEqualTo(identity.subject().toString());
                assertThat(actor.getRolesList()).containsExactly("STUDY_OWNER");
                assertThat(actor.getCorrelationId()).isNotBlank();

                var input = new CreateStudyGateway.Input("Coffee", "Compare prices", "scope-1", 2, null);
                var result = gateway.create(owner, "request-1", input, "correlation-1");
                assertThat(service.creation.getActor()).isEqualTo(actor.toBuilder().setCorrelationId("correlation-1").build());
                assertThat(service.creation.getIdempotencyKey()).isEqualTo("request-1");
                assertThat(service.creation.getInput().getProposedAudience()).isEmpty();
                assertThat(result.replayed()).isTrue();
                assertThat(result.study().id()).isEqualTo(study.getId());
                assertThat(result.study().geographicVersion()).isEqualTo(2);
                assertThat(result.study().synthetic()).isTrue();
                var controller = new StudiesController(gateway, gateway);
                var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
                var body = mapper.createObjectNode().put("businessIdea", "Coffee").put("objective", "Compare prices")
                        .put("geographicReference", "owner:quito").put("geographicVersion", 1);
                var location = body.putObject("location");
                location.put("latitude", -0.2).put("longitude", -78.5).put("radiusM", 750);
                assertThat(controller.create(owner, "area", body).getStatusCode().value()).isEqualTo(200);
                var point = service.creation.getInput().getLocation();
                assertThat(point.getLatitude()).isEqualTo(-0.2);
                assertThat(point.getLongitude()).isEqualTo(-78.5);
                assertThat(point.getRadiusM()).isEqualTo(750);
                for (String invalid : java.util.List.of("null", "{}", "{\"latitude\":1,\"longitude\":1,\"radiusM\":1.1}",
                        "{\"latitude\":1,\"longitude\":1,\"radiusM\":4294967296}")) {
                    body.set("location", mapper.readTree(invalid));
                    assertThat(controller.create(owner, "invalid", body).getStatusCode().value()).isEqualTo(400);
                }
                assertThat(service.creation.getIdempotencyKey()).isEqualTo("area");
                assertThat(page.studies()).containsExactly(result.study());
            } finally {
                channel.shutdownNow();
            }
        } finally {
            server.shutdownNow();
        }
    }
}
