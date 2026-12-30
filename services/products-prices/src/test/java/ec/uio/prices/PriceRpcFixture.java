package ec.uio.prices;

import ec.uio.contracts.geography.v1.EstablishmentLookupGrpc;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsReply;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsRequest;
import ec.uio.contracts.prices.v1.ApplyPricesRequest;
import ec.uio.contracts.prices.v1.ComparePricesRequest;
import ec.uio.contracts.prices.v1.ListPricesRequest;
import ec.uio.contracts.prices.v1.PricePublicationGrpc;
import ec.uio.contracts.prices.v1.PricesGrpc;
import ec.uio.contracts.prices.v1.PublishedPrice;
import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesReply;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyRevision;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class PriceRpcFixture {
    private volatile boolean revoked;
    private final Path tls = Path.of(System.getenv("PRICES_TEST_TLS_DIR"));
    private final JsonMapper json = JsonMapper.builder().build();
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(randomUUID().toString())
            .setActor(Actor.newBuilder().setAccountId(randomUUID().toString()).setActive(true).setVerified(true)
                    .addRoles("STUDY_OWNER").setSubject(randomUUID().toString()).setIssuer("https://synthetic.invalid"))
            .setExpected(StudyRevision.newBuilder().setStudyVersion(1).setControlEpoch(1)
                    .setScopeReference("synthetic:quito-pilot").setScopeVersion(1)).build();

    void verify(JdbcTemplate jdbc, TransactionTemplate transactions) throws Exception {
        var context = GrpcSslContexts.forServer(tls.resolve("studies.crt").toFile(), tls.resolve("studies.key").toFile())
                .trustManager(tls.resolve("ca.crt").toFile()).clientAuth(ClientAuth.REQUIRE).build();
        var authorities = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .sslContext(context)
                .addService(new StudyAuthorizationGrpc.StudyAuthorizationImplBase() {
                    @Override
                    public void resolveStudyScope(ResolveStudyScopeRequest request,
                                                  StreamObserver<AuthorizedStudyScope> observer) {
                        observer.onNext(AuthorizedStudyScope.newBuilder().setStudyId(access.getStudyId())
                                .setOwnerAccountId(access.getActor().getAccountId()).setRevision(access.getExpected())
                                .setSynthetic(true).setState("Draft").build());
                        observer.onCompleted();
                    }
                })
                .addService(new SourceRightsGrpc.SourceRightsImplBase() {
                    @Override
                    public void visibleSources(VisibleSourcesRequest request,
                                               StreamObserver<VisibleSourcesReply> observer) {
                        if (!request.getAccess().hasExpected()
                                || "offline".equals(request.getAccess().getActor().getCorrelationId())) {
                            observer.onError(Status.UNAVAILABLE.withDescription("private failure").asRuntimeException());
                            return;
                        }
                        observer.onNext(VisibleSourcesReply.newBuilder()
                                .addAllVisibleSourceIds(revoked ? java.util.List.of() : request.getSourceIdsList()).build());
                        observer.onCompleted();
                    }
                })
                .addService(new EstablishmentLookupGrpc.EstablishmentLookupImplBase() {
                    @Override
                    public void validateEstablishments(ValidateEstablishmentsRequest request,
                                                       StreamObserver<ValidateEstablishmentsReply> observer) {
                        observer.onNext(ValidateEstablishmentsReply.newBuilder()
                                .addAllActiveIds(request.getEstablishmentIdsList()).build());
                        observer.onCompleted();
                    }
                }).build().start();
        var config = new PriceConfiguration(tls.resolve("prices.crt").toFile(), tls.resolve("prices.key").toFile(),
                tls.resolve("ca.crt").toFile());
        var upstream = config.studiesChannel("127.0.0.1", authorities.getPort());
        try {
            var server = config.pricesServer(upstream, upstream, upstream, jdbc, transactions, json, 0).start();
            var facade = client(server.getPort(), "accounts");
            var evidence = client(server.getPort(), "evidence");
            try {
                exercise(facade, evidence);
            } finally {
                evidence.shutdownNow();
                facade.shutdownNow();
                server.shutdownNow();
            }
        } finally {
            upstream.shutdownNow();
            authorities.shutdownNow();
        }
    }

    private void exercise(ManagedChannel facade, ManagedChannel evidence) {
        var price = PublishedPrice.newBuilder().setEvidenceId(randomUUID().toString()).setEvidenceVersion(2)
                .setSourceId(randomUUID().toString()).setSourceVersion(1).setPolicyVersion(1)
                .setAttribution("Synthetic").setObservedOn(LocalDate.now(ZoneOffset.UTC).toString()).setMethod("MANUAL")
                .setEstablishmentId(randomUUID().toString()).setProduct("Rice").setCategory("Grain")
                .setCharacteristics("Brown").setPresentation("Bag").setQuantity("500").setUnit("g")
                .setCurrency("USD").setAmount("1.25").setPromotion(false).setTaxStatus("INCLUDED").build();
        var command = ApplyPricesRequest.newBuilder().setCommandId(randomUUID().toString()).setAccess(access)
                .addPrices(price).build();
        var query = ListPricesRequest.newBuilder().setAccess(access).setSize(10).build();
        fails(Status.Code.UNAUTHENTICATED, () -> PricePublicationGrpc.newBlockingStub(facade)
                .withDeadlineAfter(10, TimeUnit.SECONDS).applyPrices(command));
        fails(Status.Code.UNAUTHENTICATED, () -> PricesGrpc.newBlockingStub(evidence)
                .withDeadlineAfter(10, TimeUnit.SECONDS).listPrices(query));
        var writer = PricePublicationGrpc.newBlockingStub(evidence).withDeadlineAfter(15, TimeUnit.SECONDS);
        fails(Status.Code.INVALID_ARGUMENT, () -> writer.applyPrices(command.toBuilder()
                .setAccess(access.toBuilder().clearExpected()).build()));
        var receipt = writer.applyPrices(command);
        var retry = access.toBuilder().setActor(access.getActor().toBuilder().setCorrelationId("new-trace"));
        assertThat(writer.applyPrices(command.toBuilder().setAccess(retry).build())).isEqualTo(receipt);
        fails(Status.Code.ALREADY_EXISTS, () -> writer.applyPrices(command.toBuilder()
                .setPrices(0, price.toBuilder().setAmount("2")).build()));
        fails(Status.Code.INVALID_ARGUMENT, () -> writer.applyPrices(command.toBuilder()
                .setCommandId(randomUUID().toString()).setPrices(0, price.toBuilder().clearValue()).build()));
        var reader = PricesGrpc.newBlockingStub(facade).withDeadlineAfter(10, TimeUnit.SECONDS);
        var offline = access.toBuilder().clearExpected()
                .setActor(access.getActor().toBuilder().setCorrelationId("offline"));
        fails(Status.Code.UNAVAILABLE, () -> reader.listPrices(query.toBuilder().setAccess(offline).build()));
        var page = json.readTree(reader.listPrices(query.toBuilder()
                .setAccess(access.toBuilder().clearExpected()).build()).getJson());
        assertThat(page.get("total").asInt()).isOne();
        assertThat(page.get("items").get(0).get("category").asString()).isEqualTo("Grain");
        assertThat(page.get("items").get(0).get("priceId").asString()).isEqualTo(receipt.getPrices(0).getPriceId());
        var comparison = ComparePricesRequest.newBuilder().setAccess(access).setSize(10)
                .setProductId(page.get("items").get(0).get("productId").asString()).build();
        var summary = json.readTree(reader.comparePrices(comparison).getJson());
        assertThat(summary.get("unit").asString()).isEqualTo("kg");
        assertThat(summary.get("mean").decimalValue()).isEqualByComparingTo("2.50");
        revoked = true;
        assertThat(json.readTree(reader.listPrices(query).getJson()).get("total").asInt()).isZero();
        fails(Status.Code.NOT_FOUND, () -> reader.comparePrices(comparison));
        fails(Status.Code.NOT_FOUND, () -> reader.listPrices(query.toBuilder()
                .setAccess(access.toBuilder().setStudyId(randomUUID().toString())).build()));
    }

    private static void fails(Status.Code expected, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                error -> assertThat(error.getStatus().getCode()).isEqualTo(expected));
    }

    private ManagedChannel client(int port, String name) throws SSLException {
        var context = GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile())
                .keyManager(tls.resolve(name + ".crt").toFile(), tls.resolve(name + ".key").toFile()).build();
        return NettyChannelBuilder.forAddress("127.0.0.1", port).sslContext(context).build();
    }
}
