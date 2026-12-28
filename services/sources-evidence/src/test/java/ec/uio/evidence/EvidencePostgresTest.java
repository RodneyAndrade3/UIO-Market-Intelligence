package ec.uio.evidence;

import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.prices.v1.AppliedPrice;
import ec.uio.contracts.prices.v1.ApplyPricesRequest;
import ec.uio.contracts.prices.v1.PricePublicationGrpc;
import ec.uio.contracts.prices.v1.PriceReceipt;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.contracts.suppliers.v1.ApplySuppliersRequest;
import ec.uio.contracts.suppliers.v1.SupplierPublicationGrpc;
import ec.uio.contracts.suppliers.v1.SupplierPublicationReceipt;
import ec.uio.contracts.suppliers.v1.SupplierResult;
import ec.uio.evidence.adapters.out.JdbcEvidenceStore;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.EvidenceService;
import ec.uio.evidence.application.StudyAuthorization;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.application.StudyAuthorization.Authorized;
import ec.uio.evidence.application.StudyAuthorization.StudyArea;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.EvidenceValue.Establishment;
import ec.uio.evidence.domain.EvidenceValue.Price;
import ec.uio.evidence.domain.EvidenceValue.Supplier;
import ec.uio.evidence.domain.EvidenceValue.TaxStatus;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.AppliedItem;
import ec.uio.evidence.domain.Records.Decision;
import ec.uio.evidence.domain.Records.Fence;
import ec.uio.evidence.domain.Records.ImportState;
import ec.uio.evidence.domain.Records.Method;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationState;
import ec.uio.evidence.domain.Records.Receipt;
import ec.uio.evidence.domain.Records.Review;
import ec.uio.evidence.domain.Records.Rights;
import ec.uio.evidence.domain.Records.SourceDetails;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.stub.StreamObserver;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static ec.uio.evidence.domain.Records.Use.MODEL;
import static ec.uio.evidence.domain.Records.Use.REDISTRIBUTION;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("postgres")
class EvidencePostgresTest {
    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final LocalDate OBSERVED = LocalDate.parse("2026-10-01");
    private static final Fence REVISION = new Fence(1, 1, "synthetic-quito", 1);
    private static final String HEADER =
            "product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus\r\n";
    private static JdbcEvidenceStore store;
    private final UUID study = randomUUID();
    private final UUID otherStudy = randomUUID();
    private final UUID foreignStudy = randomUUID();
    private final Actor actor = new Actor(randomUUID(), "https://synthetic.invalid", randomUUID(),
            Set.of("STUDY_OWNER", "ADMIN"), "synthetic-correlation");
    private final Access access = new Access(actor, study, REVISION);
    private final Map<UUID, UUID> owners = Map.of(study, actor.accountId(), otherStudy, actor.accountId(),
            foreignStudy, randomUUID());
    private final DestinationDouble destination = new DestinationDouble();
    private final StudyAuthorization authority = (request, operation) -> new Authorized(request.studyId(),
            owners.get(request.studyId()), REVISION, "cafeteria", new StudyArea(-0.2202, -78.5123, 500));
    private final EvidenceService service = service();

    @BeforeAll
    static void migrate() {
        String url = System.getenv("EVIDENCE_TEST_DB_URL");
        if (url == null || !url.endsWith("/evidence_db")) {
            throw new IllegalStateException("Set EVIDENCE_TEST_DB_URL to a disposable evidence_db");
        }
        var data = new DriverManagerDataSource(url, System.getenv("EVIDENCE_TEST_DB_USER"),
                System.getenv("EVIDENCE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(data).cleanDisabled(true).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(data);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        store = new JdbcEvidenceStore(jdbc, tx, new EvidenceConfiguration().evidenceJson());
    }

    @Test
    void mtlsSeparatesSourceRightsFromEvidenceCommands() throws Exception {
        var tls = Path.of(System.getenv("EVIDENCE_TEST_TLS_DIR"));
        var config = new EvidenceConfiguration();
        var server = config.evidenceServer(service, config.evidenceJson(), 0, tls.resolve("evidence.crt").toFile(),
                tls.resolve("evidence.key").toFile(), tls.resolve("ca.crt").toFile()).start();
        try {
            var owner = ec.uio.contracts.studies.v1.Actor.newBuilder().setAccountId(actor.accountId().toString())
                    .setIssuer(actor.issuer()).setSubject(actor.subject().toString()).setActive(true).setVerified(true)
                    .addAllRoles(actor.roles()).build();
            var envelope = StudyAccess.newBuilder().setStudyId(study.toString()).setActor(owner)
                    .setExpected(StudyRevision.newBuilder().setStudyVersion(1).setControlEpoch(1)
                            .setScopeReference("synthetic-quito").setScopeVersion(1)).build();
            for (String name : List.of("accounts", "geography", "other", "surveys", "prices", "suppliers", "analysis")) {
                var source = createSource(Method.MANUAL, rights(true, true, false)).toString();
                var request = VisibleSourcesRequest.newBuilder().setAccess(envelope)
                        .addSourceIds(source).addSourceIds(randomUUID().toString()).build();
                var channel = EvidenceConfiguration.channel("127.0.0.1", server.getPort(),
                        tls.resolve(name + ".crt").toFile(), tls.resolve(name + ".key").toFile(),
                        tls.resolve("ca.crt").toFile());
                try {
                    var reader = SourceRightsGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
                    if (Set.of("prices", "suppliers", "analysis").contains(name)) {
                        assertEquals(List.of(source), reader.visibleSources(request).getVisibleSourceIdsList());
                        var anotherStudy = envelope.toBuilder().setStudyId(otherStudy.toString());
                        assertTrue(reader.visibleSources(request.toBuilder().setAccess(anotherStudy).build())
                                .getVisibleSourceIdsList().isEmpty());
                        var foreign = envelope.toBuilder().setStudyId(foreignStudy.toString());
                        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                                () -> reader.visibleSources(request.toBuilder().setAccess(foreign).build()))
                                .getStatus().getCode());
                        var missing = envelope.toBuilder().clearExpected();
                        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                                () -> reader.visibleSources(request.toBuilder().setAccess(missing).build()))
                                .getStatus().getCode());
                        var stale = envelope.toBuilder().setExpected(envelope.getExpected().toBuilder().setControlEpoch(2));
                        assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(StatusRuntimeException.class,
                                () -> reader.visibleSources(request.toBuilder().setAccess(stale).build()))
                                .getStatus().getCode());
                        service.rights(access, UUID.fromString(source), 1, rights(true, false, true));
                        assertTrue(reader.visibleSources(request).getVisibleSourceIdsList().isEmpty());
                        var inactive = envelope.toBuilder().setActor(owner.toBuilder().setActive(false));
                        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                                () -> reader.visibleSources(request.toBuilder().setAccess(inactive).build()))
                                .getStatus().getCode());
                        assertEquals(Status.Code.UNAUTHENTICATED, assertThrows(StatusRuntimeException.class,
                                () -> SourcesEvidenceGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                                        .execute(EvidenceRequest.getDefaultInstance())).getStatus().getCode());
                    } else {
                        assertEquals(Status.Code.UNAUTHENTICATED, assertThrows(StatusRuntimeException.class,
                                () -> reader.visibleSources(request)).getStatus().getCode());
                    }
                } finally {
                    channel.shutdownNow();
                }
            }
        } finally {
            server.shutdownNow();
        }
    }

    @Test
    void priceDispatchRequiresMatchingReceiptAndPreservesUnknownAmount() throws Exception {
        var tls = Path.of(System.getenv("EVIDENCE_TEST_TLS_DIR"));
        var context = GrpcSslContexts.forServer(tls.resolve("prices.crt").toFile(), tls.resolve("prices.key").toFile())
                .trustManager(tls.resolve("ca.crt").toFile()).clientAuth(ClientAuth.REQUIRE).build();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<ApplyPricesRequest>();
        var remote = new PricePublicationGrpc.PricePublicationImplBase() {
            @Override
            public void applyPrices(ApplyPricesRequest request, StreamObserver<PriceReceipt> reply) {
                requests.add(request);
                var item = request.getPrices(0);
                reply.onNext(PriceReceipt.newBuilder().setCommandId(request.getCommandId())
                        .setStudyId(requests.size() == 1 ? otherStudy.toString() : request.getAccess().getStudyId())
                        .setCommittedAt(NOW.toString()).setReceiptId(randomUUID().toString())
                        .addPrices(AppliedPrice.newBuilder().setEvidenceId(item.getEvidenceId())
                                .setEvidenceVersion(item.getEvidenceVersion()).setPriceId(randomUUID().toString()))
                        .build());
                reply.onCompleted();
            }
        };
        var server = NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1", 0))
                .sslContext(context).addService(remote).build().start();
        try {
            var client = new PricePublicationConfiguration();
            var channel = client.evidencePricesChannel("127.0.0.1", server.getPort(),
                    tls.resolve("evidence.crt").toFile(), tls.resolve("evidence.key").toFile(), tls.resolve("ca.crt").toFile());
            try {
                var publisher = new EvidenceService(store, authority, client.priceDestination(channel), CLOCK);
                var source = createSource(Method.MANUAL, rights(true, true, false));
                var item = randomUUID();
                var command = randomUUID();
                service.enter(access, item, source, price(null));
                service.review(access, item, 1, Decision.VERIFY, "Missing price verified", null);
                publisher.requestPublication(access, command, item, false);
                assertEquals(PublicationState.PENDING, publisher.retryPublication(access, command).state());
                var confirmed = publisher.retryPublication(access, command);
                assertEquals(PublicationState.CONFIRMED, confirmed.state());
                assertEquals(confirmed, publisher.retryPublication(access, command));
                assertEquals(2, requests.size());
                assertEquals(requests.getFirst(), requests.getLast());
                var sent = requests.getFirst().getPrices(0);
                assertFalse(sent.hasAmount());
                assertEquals("Not observed", sent.getUnknownReason());
                assertEquals(item.toString(), sent.getEvidenceId());
                assertEquals(source.toString(), sent.getSourceId());
                assertEquals(study.toString(), requests.getFirst().getAccess().getStudyId());
            } finally {
                channel.shutdownNow();
            }
        } finally {
            server.shutdownNow();
        }
    }

    @Test
    void supplierDispatchChecksRightsAndReceiptBeforeConfirmingOverMutualTls() throws Exception {
        var tls = Path.of(System.getenv("EVIDENCE_TEST_TLS_DIR"));
        var context = GrpcSslContexts.forServer(tls.resolve("suppliers.crt").toFile(), tls.resolve("suppliers.key").toFile())
                .trustManager(tls.resolve("ca.crt").toFile()).clientAuth(ClientAuth.REQUIRE).build();
        var requests = new java.util.concurrent.CopyOnWriteArrayList<ApplySuppliersRequest>();
        var remote = new SupplierPublicationGrpc.SupplierPublicationImplBase() {
            @Override
            public void applySuppliers(ApplySuppliersRequest request, StreamObserver<SupplierPublicationReceipt> reply) {
                requests.add(request);
                var item = request.getSuppliers(0);
                reply.onNext(SupplierPublicationReceipt.newBuilder().setCommandId(request.getCommandId())
                        .setStudyId(request.getAccess().getStudyId())
                        .setCommittedAt(NOW.toString()).setReceiptId(randomUUID().toString())
                        .addSuppliers(SupplierResult.newBuilder().setEvidenceId(item.getEvidenceId())
                                .setEvidenceVersion(item.getEvidenceVersion() + (requests.size() == 1 ? 1 : 0))
                                .setSupplierId(randomUUID().toString())).build());
                reply.onCompleted();
            }
        };
        var server = NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1", 0))
                .sslContext(context).addService(remote).build().start();
        try {
            var client = new SupplierPublicationConfiguration();
            var channel = client.evidenceSuppliersChannel("127.0.0.1", server.getPort(),
                    tls.resolve("evidence.crt").toFile(), tls.resolve("evidence.key").toFile(), tls.resolve("ca.crt").toFile());
            try {
                var publisher = new EvidenceService(store, authority, client.supplierDestination(channel), CLOCK);
                var source = createSource(Method.MANUAL, rights(true, true, false));
                var command = queueSupplier(publisher, source, "contact:" + randomUUID(), null);
                service.rights(access, source, 1, rights(false, true, false));
                assertKind(EvidenceProblem.Kind.DENIED, () -> publisher.retryPublication(access, command));
                assertTrue(requests.isEmpty());
                service.rights(access, source, 2, rights(true, true, false));
                assertEquals(PublicationState.PENDING, publisher.retryPublication(access, command).state());
                var confirmed = publisher.retryPublication(access, command);
                assertEquals(PublicationState.CONFIRMED, confirmed.state());
                assertEquals(confirmed, publisher.retryPublication(access, command));
                assertEquals(2, requests.size());
                assertEquals(requests.getFirst(), requests.getLast());
                var sent = requests.getFirst().getSuppliers(0);
                assertFalse(sent.hasAmount());
                assertEquals("Quote needed", sent.getUnknownReason());
                assertEquals(source.toString(), sent.getSourceId());
                assertEquals(1, sent.getPolicyVersion());

                var reference = "quote:" + randomUUID();
                var zero = queueSupplier(publisher, source, null, reference);
                assertEquals(PublicationState.CONFIRMED, publisher.retryPublication(access, zero).state());
                var quote = requests.getLast().getSuppliers(0);
                assertTrue(quote.hasAmount());
                assertEquals("0", quote.getAmount());
                assertEquals(reference, quote.getConfirmationReference());

                var legacy = queueSupplier(publisher, source, "legacy@example.invalid", null);
                assertEquals(PublicationState.REJECTED, publisher.retryPublication(access, legacy).state());
                assertEquals(3, requests.size());
            } finally {
                channel.shutdownNow();
            }
        } finally {
            server.shutdownNow();
        }
    }

    private UUID queueSupplier(EvidenceService publisher, UUID source, String contact, String reference) {
        var item = randomUUID();
        var command = randomUUID();
        var supplier = new Supplier("Synthetic supplier", "Coffee beans", "Quito", "Center", contact, "kg",
                BigDecimal.ONE, "USD", reference == null ? null : BigDecimal.ZERO,
                reference == null ? "Quote needed" : null, OBSERVED.plusDays(90), "Collection", null, reference);
        publisher.enter(access, item, source, new EvidenceValue(null, null, supplier));
        publisher.review(access, item, 1, Decision.VERIFY, "Verified", null);
        publisher.requestPublication(access, command, item, false);
        return command;
    }

    @Test
    void visibilityUsesOnlyCurrentRightsInTheAuthorizedStudy() {
        var enabled = rights(true, true, false);
        var one = createSource(Method.MANUAL, enabled);
        var two = createSource(Method.CSV, enabled);
        var ids = List.of(one, two, randomUUID());
        var version = 1;
        for (var blocked : List.of(rights(false, true, true), rights(true, false, true),
                new Rights(false, true, true, true, "storage", null, false),
                new Rights(true, true, true, true, "expired", NOW, false),
                new Rights(true, true, true, true, "revoked", null, true))) {
            service.rights(access, one, version++, blocked);
            assertEquals(List.of(two), service.visibleSources(access, ids));
        }
        service.rights(access, one, version, enabled);
        assertEquals(Set.of(one, two), Set.copyOf(service.visibleSources(access, ids)));
        assertTrue(service.visibleSources(new Access(actor, otherStudy, REVISION), ids).isEmpty());
        assertKind(EvidenceProblem.Kind.NOT_FOUND,
                () -> service.visibleSources(new Access(actor, foreignStudy, REVISION), ids));
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.visibleSources(access, List.of(one, one)));
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.visibleSources(new Access(actor, study, null), ids));
    }

    @Test
    void manualReplayReviewCorrectionDiscardAndExactParent() {
        UUID source = createSource(Method.MANUAL, rights(true, true, false));
        UUID evidence = randomUUID();
        var first = service.enter(access, evidence, source, price(null));
        assertEquals(source, first.provenance().id());
        assertEquals(1, first.current().sourceVersion());
        assertEquals(OBSERVED, first.current().observedOn());
        assertEquals(actor.accountId(), first.current().actor());
        assertEquals(NOW, first.current().recordedAt());
        assertTrue(first.stale());
        assertNull(first.current().value().price().amount());
        assertEquals(first, service().enter(access, evidence, source, price(null)));
        assertKind(EvidenceProblem.Kind.CONFLICT, () -> service.enter(access, evidence, source, price(BigDecimal.ZERO)));
        assertKind(EvidenceProblem.Kind.NOT_FOUND, () -> service.read(new Access(actor, otherStudy, null), evidence));
        assertKind(EvidenceProblem.Kind.NOT_FOUND,
                () -> service.enter(new Access(actor, otherStudy, REVISION), randomUUID(), source, price(null)));
        assertKind(EvidenceProblem.Kind.NOT_FOUND, () -> service.read(new Access(actor, foreignStudy, null), evidence));
        var wrongOwner = new Actor(randomUUID(), actor.issuer(), randomUUID(), actor.roles(), actor.correlationId());
        assertKind(EvidenceProblem.Kind.NOT_FOUND, () -> service.read(new Access(wrongOwner, study, null), evidence));
        assertKind(EvidenceProblem.Kind.NOT_FOUND, () -> service.list(new Access(wrongOwner, study, null)));
        assertEquals(evidence, service.list(access).items().getFirst().id());
        assertEquals(Review.PENDING, service.list(access).items().getFirst().review());
        service.review(access, evidence, 1, Decision.VERIFY, "Compared with the receipt", null);
        service.review(access, evidence, 2, Decision.CORRECT, "Promotion confirmed", price(BigDecimal.ZERO));
        assertKind(EvidenceProblem.Kind.CONFLICT,
                () -> service.review(access, evidence, 2, Decision.DISCARD, "Stale revision", null));
        var discarded = service.review(access, evidence, 3, Decision.DISCARD, "Receipt withdrawn", null);
        assertEquals(List.of(Review.PENDING, Review.VERIFIED, Review.PENDING, Review.DISCARDED),
                discarded.history().stream().map(item -> item.review()).toList());
        assertEquals(List.of(), service.list(access).items());
        assertNull(discarded.history().getFirst().value().price().amount());
        assertEquals(BigDecimal.ZERO, discarded.current().value().price().amount());
        assertEquals("Receipt withdrawn", discarded.current().reason());
    }

    @Test
    void invalidCsvHasLineErrorsAndConfirmationIsAtomicAndIdempotent() throws Exception {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        String valid = row("Coffee", "");
        var invalid = service.prepare(access, randomUUID(), source, Type.PRICE,
                csv(HEADER + valid + valid + row("Sugar", "-2")));
        assertEquals(ImportState.INVALID, invalid.state());
        assertEquals(List.of(3, 4), invalid.rows().stream().filter(row -> row.error() != null)
                .map(row -> row.line()).toList());
        assertKind(EvidenceProblem.Kind.CONFLICT, () -> service.confirmImport(access, invalid.id(), true));

        var batch = service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + valid + row("Sugar", "0")));
        assertTrue(batch.evidenceIds().isEmpty());
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.confirmImport(access, batch.id(), false));
        assertKind(EvidenceProblem.Kind.NOT_FOUND,
                () -> service.confirmImport(new Access(actor, otherStudy, REVISION), batch.id(), true));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> service.confirmImport(access, batch.id(), true));
            var b = workers.submit(() -> service().confirmImport(access, batch.id(), true));
            var confirmed = a.get(15, TimeUnit.SECONDS);
            assertEquals(confirmed, b.get(15, TimeUnit.SECONDS));
            assertEquals(2, confirmed.evidenceIds().size());
            var first = service.read(access, confirmed.evidenceIds().getFirst());
            assertNull(first.current().value().price().amount());
            assertEquals(Review.PENDING, first.current().review());
            assertEquals(actor.accountId(), confirmed.confirmedBy());
        }
        assertEquals(ImportState.INVALID,
                service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + valid)).state());
    }

    @Test
    void confirmationRollsBackIfACompetingBatchAlreadyImportedOneRow() {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        String duplicate = row("Coffee", "");
        String unique = row("Sugar", "0");
        var pending = service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + unique + duplicate));
        var competitor = service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + duplicate));
        service.confirmImport(access, competitor.id(), true);
        assertKind(EvidenceProblem.Kind.CONFLICT, () -> service.confirmImport(access, pending.id(), true));
        assertEquals(ImportState.PREPARED, service.readBatch(access, pending.id()).state());
        assertEquals(ImportState.PREPARED,
                service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + unique)).state());
    }

    @Test
    void keepsPublicationPendingAndPersistsReplayedOwnerReceiptExactlyOnce() {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        var staged = service.prepare(access, randomUUID(), source, Type.PRICE,
                csv(HEADER + row("Coffee", "") + row("Sugar", "0")));
        var batch = service.confirmImport(access, staged.id(), true);
        var command = randomUUID();
        assertKind(EvidenceProblem.Kind.CONFLICT, () -> service.requestPublication(access, command, batch.id(), true));
        for (UUID id : batch.evidenceIds()) {
            service.review(access, id, 1, Decision.VERIFY, "Verified against receipt", null);
        }
        assertKind(EvidenceProblem.Kind.CONFLICT,
                () -> service.requestPublication(access, randomUUID(), batch.evidenceIds().getFirst(), false));
        assertEquals(PublicationState.PENDING, service.requestPublication(access, command, batch.id(), true).state());
        assertEquals(0, destination.calls);
        assertEquals(PublicationState.PENDING, service.retryPublication(access, command).state());
        assertEquals(1, destination.applied.size());
        assertNull(destination.last.rows().getFirst().evidence().value().price().amount());
        assertEquals(PublicationState.PENDING, service().readPublication(access, command).state());
        var confirmed = service().retryPublication(access, command);
        assertEquals(PublicationState.CONFIRMED, confirmed.state());
        assertNotNull(confirmed.receipt());
        assertEquals(2, confirmed.receipt().appliedCount());
        assertEquals(confirmed, service().retryPublication(access, command));
        assertEquals(confirmed, service().requestPublication(access, command, batch.id(), true));
        assertEquals(2, destination.calls);
        assertEquals(1, destination.applied.size());
        assertKind(EvidenceProblem.Kind.CONFLICT,
                () -> service.requestPublication(access, randomUUID(), batch.id(), true));
        assertKind(EvidenceProblem.Kind.NOT_FOUND,
                () -> service.readPublication(new Access(actor, otherStudy, null), command));
    }

    @Test
    void revokedOrExpiredRightsAreRecheckedDuringReadConfirmReviewAndDispatch() {
        UUID source = createSource(Method.MANUAL, rights(true, false, false));
        UUID item = randomUUID();
        service.enter(access, item, source, price(null));
        service.review(access, item, 1, Decision.VERIFY, "Verified", null);
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.authorizeUse(access, item, REDISTRIBUTION));
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.authorizeUse(access, item, MODEL));
        service.rights(access, source, 1, rights(true, true, true));
        service.authorizeUse(access, item, MODEL);
        UUID command = randomUUID();
        service.requestPublication(access, command, item, false);
        service.rights(access, source, 2, new Rights(true, true, true, true, "synthetic", NOW, false));
        assertEquals(List.of(), service.list(access).items());
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.retryPublication(access, command));
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.read(access, item));
        assertKind(EvidenceProblem.Kind.DENIED,
                () -> service.review(access, item, 2, Decision.DISCARD, "Denied", null));
        assertEquals(0, destination.calls);

        UUID csvSource = createSource(Method.CSV, rights(true, true, true));
        var batch = service.prepare(access, randomUUID(), csvSource, Type.PRICE, csv(HEADER + row("Coffee", "")));
        service.rights(access, csvSource, 1, new Rights(true, true, true, true, "withdrawn", null, true));
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.confirmImport(access, batch.id(), true));
        assertKind(EvidenceProblem.Kind.DENIED, () -> service.readBatch(access, batch.id()));
        assertKind(EvidenceProblem.Kind.DENIED,
                () -> service.prepare(access, randomUUID(), csvSource, Type.PRICE, csv(HEADER + row("Coffee", ""))));
    }

    @Test
    void sendsSupplierAsTypedCommandAndKeepsUnknownQuoteNull() {
        UUID source = createSource(Method.MANUAL, rights(true, true, false));
        UUID id = randomUUID();
        var supplier = new Supplier("Synthetic supplier", "Coffee beans", "Quito", "Center", null, "kg",
                BigDecimal.ONE, "USD", null, "Quote needed", null, "Collection", null);
        service.enter(access, id, source, new EvidenceValue(null, null, supplier));
        service.review(access, id, 1, Decision.VERIFY, "Verified", null);
        UUID command = randomUUID();
        service.requestPublication(access, command, id, false);
        assertEquals(PublicationState.PENDING, service.retryPublication(access, command).state());
        assertEquals(Type.SUPPLIER, destination.last.type());
        assertNull(destination.last.rows().getFirst().evidence().value().supplier().amount());
        assertEquals(PublicationState.CONFIRMED, service.retryPublication(access, command).state());
    }

    private EvidenceService service() {
        return new EvidenceService(store, authority, destination, CLOCK);
    }

    @Test
    void analysisVersionsTrackAuthorizedMembershipAndConflictingObservations() {
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.analysisEvidence(new Access(actor, study, null)));
        assertKind(EvidenceProblem.Kind.NOT_FOUND,
                () -> service.analysisEvidence(new Access(actor, foreignStudy, REVISION)));
        var id = randomUUID();
        var source = randomUUID();
        var date = LocalDate.ofInstant(NOW, ZoneOffset.UTC);
        service.register(access, source, new SourceDetails("synthetic://analysis", Method.MANUAL, "Quito",
                "Owner declaration", "Synthetic owner", date, date), rights(true, true, false));
        service.enter(access, id, source, price(BigDecimal.ZERO));
        assertEquals(0, service.analysisEvidence(access).evidenceVersion());
        service.review(access, id, 1, Decision.VERIFY, "Checked", null);
        var first = service.analysisEvidence(access);
        assertEquals(1, first.evidenceVersion());
        assertEquals(first, service().analysisEvidence(access));
        assertEquals(0, first.observations().getFirst().price().amount().signum());
        assertFalse(first.observations().getFirst().conflicting());
        for (var value : List.of(price(BigDecimal.ONE), price(null))) {
            var next = randomUUID();
            service.enter(access, next, source, value);
            service.review(access, next, 1, Decision.VERIFY, "Checked", null);
        }
        var changed = service.analysisEvidence(access);
        assertEquals(2, changed.evidenceVersion());
        assertEquals(3, changed.observations().size());
        assertTrue(changed.observations().stream().allMatch(row -> row.conflicting()));
        assertTrue(changed.observations().stream().anyMatch(row -> row.price().amount() == null));
        assertTrue(service.analysisEvidence(new Access(actor, otherStudy, REVISION)).observations().isEmpty());
        service.rights(access, source, 1, rights(true, false, false));
        var withdrawn = service.analysisEvidence(access);
        assertEquals(3, withdrawn.evidenceVersion());
        assertTrue(withdrawn.observations().isEmpty());
        service.rights(access, source, 2, rights(true, true, false));
        assertEquals(4, service.analysisEvidence(access).evidenceVersion());
        var later = new EvidenceService(store, authority, destination, Clock.fixed(NOW.plusSeconds(61), ZoneOffset.UTC));
        assertTrue(later.analysisEvidence(access).observations().isEmpty());
        assertEquals(5, later.analysisEvidence(access).evidenceVersion());
    }

    @Test
    void importsNormalAndPromotionalPricesButStopsIdenticalRows() {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        String regular = row("Coffee", "5");
        String promotional = regular.replace(",false,UNKNOWN", ",true,UNKNOWN");
        var duplicate = service.prepare(access, randomUUID(), source, Type.PRICE,
                csv(HEADER + regular + promotional + regular));
        assertEquals(ImportState.INVALID, duplicate.state());
        assertNull(duplicate.rows().get(1).error());
        assertEquals("Duplicate evidence", duplicate.rows().get(2).error());

        var staged = service.prepare(access, randomUUID(), source, Type.PRICE, csv(HEADER + regular + promotional));
        var confirmed = service.confirmImport(access, staged.id(), true);
        assertEquals(2, confirmed.evidenceIds().size());
        var imported = confirmed.evidenceIds().stream().map(id -> service.read(access, id).current().value().price())
                .toList();
        assertEquals(List.of(false, true), imported.stream().map(Price::promotion).toList());
        assertEquals(imported.getFirst().amount(), imported.getLast().amount());
        assertEquals(ImportState.INVALID, service.prepare(access, randomUUID(), source, Type.PRICE,
                csv(HEADER + promotional)).state());
    }

    @Test
    void preservesSupplierQuoteTermsAndRejectsExactDuplicates() {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        String header = "name,input,location,coverage,contactReference,unit,minimumQuantity,currency,amount,"
                + "unknownReason,validThrough,delivery,conditions\r\n";
        String quote = "Synthetic supplier,beans,Quito,Quito,,kg,1,USD,12,,2026-11-01,Pickup,Payment on delivery\r\n";
        String alternate = quote.replace("2026-11-01,Pickup,Payment on delivery",
                "2026-12-01,Delivery,Prepaid");
        var batch = service.prepare(access, randomUUID(), source, Type.SUPPLIER, csv(header + quote + alternate));
        assertEquals(ImportState.PREPARED, batch.state());
        assertEquals(2, service.confirmImport(access, batch.id(), true).evidenceIds().size());
        assertEquals(ImportState.INVALID, service.prepare(access, randomUUID(), source, Type.SUPPLIER,
                csv(header + alternate)).state());
    }

    @Test
    void checksEstablishmentLengthAttributionAndAuthorizedWgs84Area() {
        UUID source = createSource(Method.MANUAL, rights(true, true, false));
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.enter(access, randomUUID(), source,
                establishment("x".repeat(201), "-0.2202", "-78.5123")));
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.enter(access, randomUUID(), source,
                establishment("Cafe outside", "-0.226", "-78.5123")));
        UUID badSource = randomUUID();
        service.register(access, badSource, new SourceDetails("synthetic://attribution", Method.MANUAL, "Quito",
                "Owner declaration", "a".repeat(501), OBSERVED, OBSERVED), rights(true, true, false));
        assertKind(EvidenceProblem.Kind.INVALID, () -> service.enter(access, randomUUID(), badSource,
                establishment("Cafe", "-0.2202", "-78.5123")));
        var item = service.enter(access, randomUUID(), source, establishment("Cafe inside", "-0.2245", "-78.5123"));
        service.review(access, item.current().id(), 1, Decision.VERIFY, "Verified", null);
        assertEquals(PublicationState.PENDING,
                service.requestPublication(access, randomUUID(), item.current().id(), false).state());
    }

    @Test
    void preservesDefinitiveRejectionAndRequeuesCorrectedBatchWithUnchangedRows() {
        UUID source = createSource(Method.CSV, rights(true, true, false));
        var prepared = service.prepare(access, randomUUID(), source, Type.PRICE,
                csv(HEADER + row("Coffee", "3") + row("Sugar", "2")));
        var batch = service.confirmImport(access, prepared.id(), true);
        for (UUID item : batch.evidenceIds()) {
            service.review(access, item, 1, Decision.VERIFY, "Verified", null);
        }
        UUID rejectedCommand = randomUUID();
        service.requestPublication(access, rejectedCommand, batch.id(), true);
        assertKind(EvidenceProblem.Kind.CONFLICT, () -> service.review(access, batch.evidenceIds().getFirst(), 2,
                Decision.CORRECT, "Pending", price(BigDecimal.TEN)));
        destination.rejection = "INVALID_PRICE_OBSERVATION";
        var rejected = service.retryPublication(access, rejectedCommand);
        assertEquals(PublicationState.REJECTED, rejected.state());
        assertEquals("INVALID_PRICE_OBSERVATION", rejected.rejection().code());
        assertEquals(rejected, service().retryPublication(access, rejectedCommand));
        assertEquals(rejected, service().requestPublication(access, rejectedCommand, batch.id(), true));
        assertEquals(1, destination.calls);
        assertKind(EvidenceProblem.Kind.CONFLICT,
                () -> service.requestPublication(access, randomUUID(), batch.id(), true));

        UUID changed = batch.evidenceIds().getFirst();
        service.review(access, changed, 2, Decision.CORRECT, "Corrected price", price(BigDecimal.TEN));
        service.review(access, changed, 3, Decision.VERIFY, "Verified correction", null);
        destination.rejection = null;
        UUID nextCommand = randomUUID();
        assertEquals(PublicationState.PENDING, service.requestPublication(access, nextCommand, batch.id(), true).state());
        assertEquals(PublicationState.CONFIRMED, service.retryPublication(access, nextCommand).state());
        assertEquals(List.of(4, 2), destination.last.rows().stream().map(row -> row.evidence().version()).toList());
        assertEquals(rejected, service().readPublication(access, rejectedCommand));
        assertEquals(1, destination.applied.size());
    }

    private UUID createSource(Method method, Rights rights) {
        UUID id = randomUUID();
        service.register(access, id, new SourceDetails("synthetic://owner-records", method, "Bounded Quito pilot",
                "Owner declaration", "Synthetic owner", OBSERVED, OBSERVED), rights);
        return id;
    }

    private Rights rights(boolean display, boolean redistribute, boolean model) {
        return new Rights(true, display, redistribute, model, "synthetic-approval", NOW.plusSeconds(60), false);
    }

    private static void assertKind(EvidenceProblem.Kind expected, org.junit.jupiter.api.function.Executable action) {
        assertEquals(expected, assertThrows(EvidenceProblem.class, action).kind());
    }

    private EvidenceValue price(BigDecimal amount) {
        return new EvidenceValue(null, new Price("Coffee", "Bag", BigDecimal.ONE, "kg", "USD", amount,
                amount == null ? "Not observed" : null, study, false, TaxStatus.UNKNOWN), null);
    }

    private static EvidenceValue establishment(String name, String latitude, String longitude) {
        return new EvidenceValue(new Establishment(name, "cafeteria", "Quito", new BigDecimal(latitude),
                new BigDecimal(longitude)), null, null);
    }

    private String row(String product, String amount) {
        return product + ",Bag,1,kg,USD," + amount + "," + (amount.isEmpty() ? "Not observed" : "") + "," + study
                + ",false,UNKNOWN\r\n";
    }

    private static byte[] csv(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static final class DestinationDouble implements Destination {
        private final Map<UUID, Receipt> applied = new java.util.HashMap<>();
        private int calls;
        private Publication last;
        private String rejection;

        @Override
        public Outcome apply(Publication command, Actor actor) {
            last = command;
            assertFalse(command.rows().isEmpty());
            assertEquals(command.actor(), actor.accountId());
            calls++;
            if (rejection != null) {
                return new Rejected(rejection);
            }
            Receipt receipt = applied.computeIfAbsent(command.commandId(), id -> new Receipt(id, command.studyId(),
                    command.type(), randomUUID(), NOW, command.rows().size(), command.rows().stream()
                            .map(row -> new AppliedItem(row.evidence().id(), row.evidence().version(), randomUUID()))
                            .toList()));
            return calls == 1 ? new Pending() : new Applied(receipt);
        }
    }
}
