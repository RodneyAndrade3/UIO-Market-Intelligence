package ec.uio.reports;

import ec.uio.contracts.analysis.v1.AnalysisSnapshot;
import ec.uio.contracts.analysis.v1.AnalysisSnapshotsGrpc;
import ec.uio.contracts.reports.v1.CreateReport;
import ec.uio.contracts.reports.v1.EditReport;
import ec.uio.contracts.reports.v1.OwnerNote;
import ec.uio.contracts.reports.v1.ReportReply;
import ec.uio.contracts.reports.v1.ReportVersion;
import ec.uio.contracts.reports.v1.ReportsGrpc;
import ec.uio.contracts.reports.v1.ReviewReport;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.reports.application.ReportStore;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("postgres")
class ReportPostgresTest {
    private static final Path TLS = Path.of(System.getenv("REPORTS_TEST_TLS"));
    private static final Clock CLOCK = Clock.systemUTC();
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private final String account = randomUUID().toString();
    private final String study = randomUUID().toString();
    private String snapshot = randomUUID().toString();
    private final StudyRevision revision = StudyRevision.newBuilder().setStudyVersion(4).setControlEpoch(2)
            .setScopeReference("synthetic:quito-pilot").setScopeVersion(1).build();
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(study).setExpected(revision)
            .setActor(Actor.newBuilder().setAccountId(account).setActive(true).setVerified(true).addRoles("STUDY_OWNER"))
            .build();
    private final AtomicInteger snapshots = new AtomicInteger();
    private final List<ManagedChannel> channels = new ArrayList<>();
    private final List<Server> servers = new ArrayList<>();
    private volatile boolean withdrawn;
    private volatile int changeAt = Integer.MAX_VALUE;
    private volatile String coverage = "Quito";
    private ReportsGrpc.ReportsBlockingStub client;
    private Server app;
    @TempDir Path directory;

    @BeforeAll
    static void migrate() {
        int port = Integer.parseInt(System.getenv("REPORTS_TEST_PORT"));
        var db = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + port + "/reports_test",
                "reports_tester", System.getenv("REPORTS_TEST_PASSWORD"));
        Flyway.configure().dataSource(db).cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
    }

    private ManagedChannel connect(String name, Server server) throws Exception {
        var channel = ReportsApplication.channel(TLS, name, "127.0.0.1", server.getPort());
        channels.add(channel);
        return channel;
    }

    @BeforeEach
    void start() throws Exception {
        Server studies = ReportsApplication.server(TLS, "studies", 0, "spiffe://uio/ms-09",
                new StudyAuthorizationGrpc.StudyAuthorizationImplBase() {
                    @Override
                    public void resolveStudyScope(ResolveStudyScopeRequest request,
                                                  StreamObserver<AuthorizedStudyScope> observer) {
                        if (request.getOperationValue() != 13 && request.getOperationValue() != 14) {
                            observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
                            return;
                        }
                        observer.onNext(AuthorizedStudyScope.newBuilder().setStudyId(study).setOwnerAccountId(account)
                                .setState("Draft").setRevision(revision).build());
                        observer.onCompleted();
                    }
                });
        servers.add(studies);
        Server analysis = ReportsApplication.server(TLS, "analysis", 0, "spiffe://uio/ms-09",
                new AnalysisSnapshotsGrpc.AnalysisSnapshotsImplBase() {
                    @Override
                    public void getSnapshot(StudyAccess request, StreamObserver<AnalysisSnapshot> observer) {
                        if (withdrawn || snapshots.incrementAndGet() >= changeAt) {
                            observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
                            return;
                        }
                        String json = """
                                {"study":{"id":"%s","ownerAccountId":"%s","cut":{"snapshotId":"%s",
                                "studyVersion":4,"evidenceVersion":1,"cutoff":"2025-11-18T10:00:00Z"}},
                                "geographicCoverage":"%s","limitations":["Synthetic study"],"findings":{"GAPS":[
                                {"kind":"INTERPRETATION","text":"Faltan cotizaciones","source":{"reference":"Local",
                                "version":"v1","observedOn":"2025-11-18","rights":"private"},"sample":null}]}}
                                """.formatted(study, account, snapshot, coverage);
                        observer.onNext(AnalysisSnapshot.newBuilder().setSnapshotJson(json).build());
                        observer.onCompleted();
                    }
                });
        servers.add(analysis);
        client = replica();
    }

    private ReportsGrpc.ReportsBlockingStub replica() throws Exception {
        var rpc = new ReportRpc(connect("reports", servers.get(0)), connect("reports", servers.get(1)),
                new ReportStore(jdbc, tx, CLOCK), PrivateObjects.disk(directory), CLOCK);
        app = ReportsApplication.server(TLS, "reports", 0, "spiffe://uio/ms-01", rpc);
        servers.add(app);
        return ReportsGrpc.newBlockingStub(connect("accounts", app)).withDeadlineAfter(90, TimeUnit.SECONDS);
    }

    @AfterEach
    void close() {
        channels.forEach(ManagedChannel::shutdownNow);
        servers.forEach(Server::shutdownNow);
    }

    private ReportReply create() {
        return client.create(CreateReport.newBuilder().setAccess(access).build());
    }

    private ReportVersion version(ReportReply draft) {
        return ReportVersion.newBuilder().setAccess(access).setReportId(draft.getReportId())
                .setVersion(draft.getCurrent().getVersion()).build();
    }

    private ReviewReport review(ReportReply draft) {
        return ReviewReport.newBuilder().setAccess(access).setReportId(draft.getReportId())
                .setExpected(draft.getCurrent()).setConfirmed(true).build();
    }

    private void fails(Status.Code code, Runnable operation) {
        var exception = assertThrows(StatusRuntimeException.class, operation::run);
        assertEquals(code, exception.getStatus().getCode());
    }

    @Test
    void reviewedEditsSurviveRestartAndPrivatePdfRequiresFreshRights() throws Exception {
        var draft = create();
        fails(Status.Code.FAILED_PRECONDITION, () -> client.export(version(draft)));
        var edit = EditReport.newBuilder().setAccess(access).setReportId(draft.getReportId())
                .setExpected(draft.getCurrent()).addNotes(OwnerNote.newBuilder().setTopic("GAPS")
                        .setText("Revisión del café")).build();
        var next = client.edit(edit);
        assertEquals(2, next.getCurrent().getVersion());
        fails(Status.Code.FAILED_PRECONDITION, () -> client.review(review(draft)));
        fails(Status.Code.FAILED_PRECONDITION, () -> client.review(review(next).toBuilder().setConfirmed(false).build()));
        var reviewed = client.review(review(next));
        app.shutdownNow();
        client = replica();
        assertEquals(reviewed, client.read(version(next)));
        assertEquals(draft, client.read(version(draft)));
        var pdf = client.export(version(next));
        assertEquals(next.getCurrent().getDigest(), pdf.getDigest());
        try (var document = Loader.loadPDF(pdf.getPdf().toByteArray())) {
            String text = new PDFTextStripper().getText(document);
            assertTrue(text.contains("Revisión del café"));
            assertTrue(text.contains("Faltan cotizaciones"));
            assertTrue(text.contains(next.getCurrent().getDigest()));
        }
        try (var files = Files.list(directory)) {
            assertEquals(1, files.count());
        }
        withdrawn = true;
        fails(Status.Code.NOT_FOUND, () -> client.read(version(next)));
        fails(Status.Code.NOT_FOUND, () -> client.export(version(next)));
    }

    @Test
    void revocationAfterArchiveWriteReturnsNoResponseBytes() throws Exception {
        var draft = create();
        var reviewed = client.review(review(draft));
        // Resolve, immediately recheck, archive, then reject the final pre-delivery check.
        changeAt = snapshots.get() + 3;
        fails(Status.Code.NOT_FOUND, () -> client.export(version(reviewed)));
        assertEquals(changeAt, snapshots.get());
        try (var files = Files.list(directory)) {
            assertEquals(1, files.count());
        }
        changeAt = Integer.MAX_VALUE;
        assertEquals(reviewed.getCurrent().getDigest(), client.export(version(reviewed)).getDigest());
        try (var files = Files.list(directory)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void rejectsWrongWorkloadWrongParentForeignActorAndStaleScope() throws Exception {
        var draft = create();
        var intruder = ReportsGrpc.newBlockingStub(connect("other", app)).withDeadlineAfter(5, TimeUnit.SECONDS);
        fails(Status.Code.UNAUTHENTICATED, () -> intruder.read(version(draft)));
        var foreign = access.toBuilder().setActor(access.getActor().toBuilder().setAccountId(randomUUID().toString()));
        fails(Status.Code.NOT_FOUND, () -> client.read(version(draft).toBuilder().setAccess(foreign).build()));
        var wrong = access.toBuilder().setStudyId(randomUUID().toString());
        fails(Status.Code.NOT_FOUND, () -> client.read(version(draft).toBuilder().setAccess(wrong).build()));
        var stale = access.toBuilder().setExpected(revision.toBuilder().setControlEpoch(1));
        fails(Status.Code.FAILED_PRECONDITION, () -> client.review(review(draft).toBuilder().setAccess(stale).build()));
        coverage = "Different";
        fails(Status.Code.FAILED_PRECONDITION, this::create);
        fails(Status.Code.FAILED_PRECONDITION, () -> client.read(version(draft)));
    }

    @Test
    void lastReturnsNewestReportRevisionOnlyForCurrentOwnerAndCut() throws Exception {
        fails(Status.Code.NOT_FOUND, () -> client.last(access));
        var older = create();
        var newest = create();
        assertEquals(newest, client.last(access));
        var approved = client.review(review(newest));
        assertEquals(approved, replica().last(access));
        assertEquals(older, client.read(version(older)));
        var unauthorized = access.toBuilder().setActor(access.getActor().toBuilder().clearRoles().addRoles("ADMIN")).build();
        fails(Status.Code.NOT_FOUND, () -> client.last(unauthorized));
        var foreign = access.toBuilder().setActor(access.getActor().toBuilder()
                .setAccountId(randomUUID().toString())).build();
        fails(Status.Code.NOT_FOUND, () -> client.last(foreign));
        var intruder = ReportsGrpc.newBlockingStub(connect("other", app));
        fails(Status.Code.UNAUTHENTICATED, () -> intruder.last(access));
        snapshot = randomUUID().toString();
        fails(Status.Code.NOT_FOUND, () -> client.last(access));
        fails(Status.Code.NOT_FOUND, () -> client.read(version(older)));
    }

    @Test
    void lastRechecksSnapshotBeforeDelivery() {
        create();
        changeAt = snapshots.get() + 2;
        fails(Status.Code.NOT_FOUND, () -> client.last(access));
        assertEquals(changeAt, snapshots.get());
    }

    @Test
    void rightsWithdrawnBeforeCommitRollBackRevision() {
        changeAt = 2;
        fails(Status.Code.NOT_FOUND, this::create);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reports.revision WHERE study_id = ?::uuid",
                Integer.class, study));
    }

    @Test
    @Tag("load")
    void competingApprovalsAcrossTwoServersAndOneHundredReads() throws Exception {
        var second = replica();
        var draft = create();
        var request = review(draft);
        var timings = new ConcurrentLinkedQueue<Long>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<java.util.concurrent.Future<Boolean>> approvals = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                var target = i % 2 == 0 ? client : second;
                approvals.add(pool.submit(() -> {
                    try {
                        target.review(request);
                        return true;
                    } catch (StatusRuntimeException e) {
                        if (e.getStatus().getCode() != Status.Code.FAILED_PRECONDITION) throw e;
                        return false;
                    }
                }));
            }
            int approved = 0;
            for (var result : approvals) if (result.get()) approved++;
            assertEquals(1, approved);
            List<java.util.concurrent.Future<?>> reads = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                var target = i % 2 == 0 ? client : second;
                reads.add(pool.submit(() -> {
                    long start = System.nanoTime();
                    assertEquals("REVIEWED", target.read(version(draft)).getStatus());
                    timings.add(System.nanoTime() - start);
                }));
            }
            for (var read : reads) read.get();
            assertEquals(100, timings.size());
            long p95 = timings.stream().sorted().toList().get(94) / 1_000_000;
            System.out.println("approvals=1/8 reads=100 failures=0 concurrency=4 p95_ms=" + p95);
        }
    }
}
