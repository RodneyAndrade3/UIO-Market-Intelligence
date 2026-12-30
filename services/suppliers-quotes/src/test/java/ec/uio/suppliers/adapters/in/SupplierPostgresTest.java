package ec.uio.suppliers.adapters.in;

import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesReply;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.contracts.suppliers.v1.ApplySuppliersRequest;
import ec.uio.contracts.suppliers.v1.GetSupplierRequest;
import ec.uio.contracts.suppliers.v1.ListSuppliersRequest;
import ec.uio.contracts.suppliers.v1.PublishedSupplier;
import ec.uio.contracts.suppliers.v1.SupplierPublicationGrpc;
import ec.uio.contracts.suppliers.v1.SuppliersGrpc;
import ec.uio.suppliers.adapters.out.JdbcSupplierStore;
import ec.uio.suppliers.adapters.out.StudyGate;
import ec.uio.suppliers.application.SupplierService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("postgres")
class SupplierPostgresTest {
    private static final StudyRevision REVISION = StudyRevision.newBuilder().setStudyVersion(1).setControlEpoch(1)
            .setScopeReference("synthetic:quito-pilot").setScopeVersion(1).build();
    private static final String OWNER = randomUUID().toString();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final InetSocketAddress LOCAL = new InetSocketAddress("127.0.0.1", 0);
    private static ManagedChannel authority;
    private static ManagedChannel client;
    private static Server studies;
    private static Server server;
    private static JdbcSupplierStore store;
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(randomUUID().toString())
            .setActor(Actor.newBuilder().setAccountId(OWNER)).setExpected(REVISION).build();
    private final SupplierPublicationGrpc.SupplierPublicationBlockingStub publisher =
            SupplierPublicationGrpc.newBlockingStub(client).withDeadlineAfter(30, TimeUnit.SECONDS);
    private final SuppliersGrpc.SuppliersBlockingStub reader =
            SuppliersGrpc.newBlockingStub(client).withDeadlineAfter(30, TimeUnit.SECONDS);

    @BeforeAll
    static void start() throws Exception {
        String url = System.getenv("SUPPLIERS_TEST_DB_URL");
        if (url == null || !url.endsWith("/suppliers_db")) {
            throw new IllegalStateException("Set SUPPLIERS_TEST_DB_URL to a disposable suppliers_db");
        }
        var data = new DriverManagerDataSource(url, System.getenv("SUPPLIERS_TEST_DB_USER"),
                System.getenv("SUPPLIERS_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(data).cleanDisabled(true).load().migrate();
        store = new JdbcSupplierStore(JdbcClient.create(data), new DataSourceTransactionManager(data), JSON);
        studies = NettyServerBuilder.forAddress(LOCAL).addService(new Authority())
                .addService(new SourceRightsGrpc.SourceRightsImplBase() {
                    @Override
                    public void visibleSources(VisibleSourcesRequest request,
                                               StreamObserver<VisibleSourcesReply> observer) {
                        if (!request.getAccess().hasExpected()
                                || "offline".equals(request.getAccess().getActor().getCorrelationId())) {
                            observer.onError(Status.UNAVAILABLE.withDescription("private failure").asRuntimeException());
                            return;
                        }
                        if ("revoked".equals(request.getAccess().getActor().getCorrelationId())) {
                            observer.onNext(VisibleSourcesReply.getDefaultInstance());
                            observer.onCompleted();
                            return;
                        }
                        observer.onNext(VisibleSourcesReply.newBuilder()
                                .addAllVisibleSourceIds(request.getSourceIdsList()).build());
                        observer.onCompleted();
                    }
                }).build().start();
        authority = localChannel(studies);
        var gate = new StudyGate(authority, authority);
        var service = new SupplierService(store, Clock.systemUTC());
        server = NettyServerBuilder.forAddress(LOCAL).addService(new SupplierPublication(gate, service))
                .addService(new SupplierQueries(gate, service, JSON)).build().start();
        client = localChannel(server);
    }

    @AfterAll
    static void shutdown() {
        if (client != null) client.shutdownNow();
        if (server != null) server.shutdownNow();
        if (authority != null) authority.shutdownNow();
        if (studies != null) studies.shutdownNow();
    }

    @Test
    void concurrentRetriesReturnOneReceiptAndCorrectionsRetainHistory() throws Exception {
        var first = supplier("Synthetic").setAmount("0").setValidThrough("2099-02-02")
                .setConfirmationReference("quote:" + randomUUID()).build();
        var command = request().addSuppliers(first).build();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> publisher.applySuppliers(command));
            var right = executor.submit(() -> publisher.applySuppliers(command));
            var receipt = left.get(20, TimeUnit.SECONDS);
            assertThat(right.get(20, TimeUnit.SECONDS)).isEqualTo(receipt);
            var retry = command.toBuilder();
            retry.getAccessBuilder().getActorBuilder().setCorrelationId("retry");
            assertThat(publisher.applySuppliers(retry.build())).isEqualTo(receipt);
            var conflict = command.toBuilder().setSuppliers(0, first.toBuilder().setAmount("1")).build();
            fails(Status.Code.ALREADY_EXISTS, () -> publisher.applySuppliers(conflict));

            String supplier = receipt.getSuppliers(0).getSupplierId();
            var detail = GetSupplierRequest.newBuilder().setAccess(access).setSupplierId(supplier).build();
            var offline = access.toBuilder().clearExpected()
                    .setActor(access.getActor().toBuilder().setCorrelationId("offline"));
            fails(Status.Code.UNAVAILABLE, () -> reader.getSupplier(detail.toBuilder().setAccess(offline).build()));
            fails(Status.Code.UNAVAILABLE, () -> reader.listSuppliers(ListSuppliersRequest.newBuilder()
                    .setAccess(offline).build()));
            var before = JSON.readTree(reader.getSupplier(detail.toBuilder().setAccess(access.toBuilder()
                    .clearExpected()).build()).getJson()).get("quotes").get(0);
            assertThat(before.get("amount").decimalValue()).isEqualByComparingTo("0");
            assertThat(before.get("kind").asString()).isEqualTo("CONFIRMED_QUOTE");
            var correction = first.toBuilder().setEvidenceVersion(4).clearAmount().setUnknownReason("Quote needed")
                    .clearConfirmationReference().build();
            for (var tampered : java.util.List.of(
                    correction.toBuilder().setSourceId(randomUUID().toString()),
                    correction.toBuilder().setSourceVersion(2).setPolicyVersion(2),
                    correction.toBuilder().setObservedOn("2026-01-02"))) {
                fails(Status.Code.INVALID_ARGUMENT, () -> publisher.applySuppliers(request()
                        .addSuppliers(tampered).build()));
            }
            publisher.applySuppliers(request().addSuppliers(correction).build());
            var after = JSON.readTree(reader.getSupplier(detail).getJson());
            assertThat(after.get("history").size()).isEqualTo(2);
            assertThat(after.get("quotes").size()).isOne();
            assertThat(after.get("quotes").get(0).get("amount").isNull()).isTrue();
            assertThat(after.get("quotes").get(0).get("kind").asString()).isEqualTo("QUOTE_NEEDED");
            fails(Status.Code.ALREADY_EXISTS, () -> publisher.applySuppliers(request().addSuppliers(first).build()));
            fails(Status.Code.NOT_FOUND, () -> reader.getSupplier(detail.toBuilder()
                    .setAccess(access.toBuilder().setStudyId(randomUUID().toString())).build()));
        }
    }

    @Test
    void revokingSourceRightsHidesBothSupplierHistoryAndComparisonResults() {
        var item = supplier("Synthetic").setObservedOn(java.time.LocalDate.now(Clock.systemUTC()).toString())
                .setValidThrough("2099-02-02").build();
        var receipt = publisher.applySuppliers(request().addSuppliers(item).build());
        var query = ListSuppliersRequest.newBuilder().setAccess(access).build();
        var detail = GetSupplierRequest.newBuilder().setSupplierId(receipt.getSuppliers(0).getSupplierId())
                .setAccess(access).build();
        var original = JSON.readTree(reader.listSuppliers(query).getJson());
        assertThat(original.get("comparisons").size()).isOne();
        assertThat(JSON.readTree(reader.getSupplier(detail).getJson()).get("history").size()).isOne();

        var revoked = access.toBuilder().setActor(access.getActor().toBuilder().setCorrelationId("revoked"));
        var hidden = JSON.readTree(reader.listSuppliers(query.toBuilder().setAccess(revoked).build()).getJson());
        assertThat(hidden.get("total").asInt()).isZero();
        assertThat(hidden.get("suppliers").size()).isZero();
        assertThat(hidden.get("comparisons").size()).isZero();
        fails(Status.Code.NOT_FOUND, () -> reader.getSupplier(detail.toBuilder().setAccess(revoked).build()));
    }

    @Test
    void invalidBatchRollsBackAndQueriesEnforceAccessAndLimits() {
        var item = supplier("Synthetic").build();
        var revoked = request().addSuppliers(item);
        revoked.getAccessBuilder().getActorBuilder().setCorrelationId("revoke-before-commit");
        fails(Status.Code.FAILED_PRECONDITION, () -> publisher.applySuppliers(revoked.build()));
        assertThat(store.delivery(UUID.fromString(access.getStudyId()), UUID.fromString(revoked.getCommandId())))
                .isEmpty();
        var invalid = request().addSuppliers(item).addSuppliers(item).build();
        fails(Status.Code.INVALID_ARGUMENT, () -> publisher.applySuppliers(invalid));
        assertThat(store.current(UUID.fromString(access.getStudyId()))).isEmpty();
        fails(Status.Code.INVALID_ARGUMENT, () -> publisher.applySuppliers(request()
                .addSuppliers(supplier("Private").setContactReference("raw@example.invalid")).build()));
        fails(Status.Code.FAILED_PRECONDITION, () -> publisher.applySuppliers(request()
                .setAccess(access.toBuilder().setExpected(REVISION.toBuilder().setControlEpoch(2)))
                .addSuppliers(item).build()));
        var query = ListSuppliersRequest.newBuilder().setAccess(access).setLimit(50).build();
        fails(Status.Code.NOT_FOUND, () -> reader.listSuppliers(query.toBuilder()
                .setAccess(access.toBuilder().clearActor()).build()));
        fails(Status.Code.INVALID_ARGUMENT, () -> reader.listSuppliers(query.toBuilder().setLimit(51).build()));

        var batch = request();
        for (int i = 0; i < 100; i++) batch.addSuppliers(supplier("Business " + i));
        publisher.applySuppliers(batch.build());
        fails(Status.Code.INVALID_ARGUMENT, () -> publisher.applySuppliers(request()
                .addSuppliers(supplier("Business 101")).build()));
        publisher.applySuppliers(request().addSuppliers(supplier("BUSINESS  1").setInput("tea")).build());
        var page = JSON.readTree(reader.listSuppliers(query).getJson());
        assertThat(page.get("suppliers").size()).isEqualTo(50);
        assertThat(page.get("total").asInt()).isEqualTo(100);
        var tea = JSON.readTree(reader.listSuppliers(query.toBuilder().setInput("TEA").build()).getJson());
        assertThat(tea.get("total").asInt()).isOne();
        assertThat(tea.get("suppliers").get(0).get("quotes").size()).isOne();
    }

    @Test
    void plaintextCannotAssertAWorkloadIdentity() throws Exception {
        var protectedServer = NettyServerBuilder.forAddress(LOCAL)
                .addService(ServerInterceptors.intercept(new SupplierPublication(new StudyGate(authority, authority),
                        new SupplierService(store, Clock.systemUTC())), new WorkloadIdentity("spiffe://uio/ms-04")))
                .build().start();
        var channel = localChannel(protectedServer);
        try {
            fails(Status.Code.UNAUTHENTICATED, () -> SupplierPublicationGrpc.newBlockingStub(channel)
                    .applySuppliers(request().addSuppliers(supplier("Forbidden")).build()));
        } finally {
            channel.shutdownNow();
            protectedServer.shutdownNow();
        }
    }

    @Test
    void productionServerSeparatesEvidencePublicationAndFacadeReads() throws Exception {
        String folder = System.getenv("SUPPLIERS_TEST_TLS_DIR");
        if (folder == null || folder.isBlank()) {
            throw new IllegalStateException("Set SUPPLIERS_TEST_TLS_DIR to the directory generated by scripts/study_tls.py");
        }
        Path tls = Path.of(folder);
        var real = new SuppliersGrpcConfiguration().suppliersServer(authority, authority, store, JSON, 0,
                tls.resolve("suppliers.crt").toFile(), tls.resolve("suppliers.key").toFile(),
                tls.resolve("ca.crt").toFile()).start();
        var accounts = secureChannel(tls, "accounts", real);
        var evidence = secureChannel(tls, "evidence", real);
        try {
            var write = request().addSuppliers(supplier("Synthetic")).build();
            var read = ListSuppliersRequest.newBuilder().setAccess(access).build();
            fails(Status.Code.UNAUTHENTICATED, () -> SupplierPublicationGrpc.newBlockingStub(accounts)
                    .applySuppliers(write));
            fails(Status.Code.UNAUTHENTICATED, () -> SuppliersGrpc.newBlockingStub(evidence).listSuppliers(read));
            SupplierPublicationGrpc.newBlockingStub(evidence).applySuppliers(write);
            var page = JSON.readTree(SuppliersGrpc.newBlockingStub(accounts).listSuppliers(read).getJson());
            assertThat(page.get("total").asInt()).isOne();
        } finally {
            accounts.shutdownNow();
            evidence.shutdownNow();
            real.shutdownNow();
        }
    }

    private static ManagedChannel secureChannel(Path tls, String name, Server target) throws Exception {
        var context = GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile())
                .keyManager(tls.resolve(name + ".crt").toFile(), tls.resolve(name + ".key").toFile()).build();
        return NettyChannelBuilder.forAddress("127.0.0.1", target.getPort()).sslContext(context).build();
    }

    private static ManagedChannel localChannel(Server target) {
        return NettyChannelBuilder.forAddress("127.0.0.1", target.getPort()).usePlaintext().build();
    }

    private ApplySuppliersRequest.Builder request() {
        return ApplySuppliersRequest.newBuilder().setAccess(access).setCommandId(randomUUID().toString());
    }

    private static PublishedSupplier.Builder supplier(String name) {
        return PublishedSupplier.newBuilder().setName(name).setEvidenceId(randomUUID().toString())
                .setEvidenceVersion(2).setSourceId(randomUUID().toString()).setSourceVersion(1).setPolicyVersion(1)
                .setAttribution("Synthetic owner").setObservedOn("2026-01-01").setLocation("Quito")
                .setCoverage("Center").setContactReference("contact:" + randomUUID()).setInput("coffee")
                .setUnit("kg").setCurrency("USD").setMinimumQuantity("1").setAmount("10");
    }

    private static void fails(Status.Code expected, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                error -> assertThat(error.getStatus().getCode()).isEqualTo(expected));
    }

    private static final class Authority extends StudyAuthorizationGrpc.StudyAuthorizationImplBase {
        private final java.util.Set<String> authorized = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public void resolveStudyScope(ResolveStudyScopeRequest request, StreamObserver<AuthorizedStudyScope> observer) {
            var access = request.getAccess();
            if (!OWNER.equals(access.getActor().getAccountId())) {
                observer.onError(Status.NOT_FOUND.asRuntimeException());
            } else if ("revoke-before-commit".equals(access.getActor().getCorrelationId())
                    && !authorized.add(access.getStudyId())) {
                observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
            } else if (request.getOperation() != StudyOperation.SUPPLIER_READ
                    && request.getOperation() != StudyOperation.SUPPLIER_WRITE) {
                observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
            } else {
                observer.onNext(AuthorizedStudyScope.newBuilder().setStudyId(access.getStudyId())
                        .setRevision(REVISION).setState("Draft").setSynthetic(true).setOwnerAccountId(OWNER).build());
                observer.onCompleted();
            }
        }
    }
}
