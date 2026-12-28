package ec.uio.analysis;

import ec.uio.analysis.adapters.in.ServiceIdentityInterceptor;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.contracts.analysis.v1.AnalysisSnapshotsGrpc;
import ec.uio.contracts.analysis.v1.AssessRequest;
import ec.uio.contracts.analysis.v1.DecisionRequest;
import ec.uio.contracts.analysis.v1.GapAnalysisGrpc;
import ec.uio.contracts.analysis.v1.PlanRequest;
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
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.stub.StreamObserver;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnalysisPostgresTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OWNER = UUID.randomUUID().toString();
    private static final StudyRevision EXPECTED = StudyRevision.newBuilder().setStudyVersion(1)
            .setControlEpoch(1).setScopeReference("synthetic:quito-pilot").setScopeVersion(1).build();
    private final AtomicBoolean visible = new AtomicBoolean(true);
    private final AtomicBoolean authorized = new AtomicBoolean(true);
    private final List<ManagedChannel> channels = new ArrayList<>();
    private ConfigurableApplicationContext app;
    private Server peers;
    private GapAnalysisGrpc.GapAnalysisBlockingStub gateway;
    private AnalysisSnapshotsGrpc.AnalysisSnapshotsBlockingStub reports;

    private static File file(String name) {
        return new File(System.getenv("ANALYSIS_TEST_TLS"), name);
    }

    @BeforeAll
    void start() throws IOException {
        var tls = GrpcSslContexts.forServer(file("studies.crt"), file("studies.key"))
                .trustManager(file("ca.crt")).clientAuth(ClientAuth.REQUIRE).build();
        var onlyAnalysis = new ServiceIdentityInterceptor("spiffe://uio/ms-08");
        peers = NettyServerBuilder.forPort(0).sslContext(tls)
                .addService(ServerInterceptors.intercept(new Scope(), onlyAnalysis))
                .addService(ServerInterceptors.intercept(new Rights(), onlyAnalysis)).build().start();
        launch();
    }

    private void launch() throws IOException {
        int port = Integer.parseInt(System.getenv("ANALYSIS_TEST_PORT"));
        app = new SpringApplicationBuilder(AnalysisApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.username=postgres", "--spring.datasource.password=" + System.getenv("POSTGRES_PASSWORD"),
                        "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + port + "/analysis_db",
                        "--SERVICE_TRUST_CERTIFICATE=" + file("ca.crt"), "--SERVICE_CERTIFICATE=" + file("analysis.crt"),
                        "--SERVICE_PRIVATE_KEY=" + file("analysis.key"), "--ANALYSIS_GRPC_PORT=0",
                        "--STUDIES_GRPC_HOST=localhost", "--STUDIES_GRPC_PORT=" + peers.getPort(),
                        "--EVIDENCE_GRPC_HOST=localhost", "--EVIDENCE_GRPC_PORT=" + peers.getPort());
        gateway = GapAnalysisGrpc.newBlockingStub(channel("accounts"));
        reports = AnalysisSnapshotsGrpc.newBlockingStub(channel("reports"));
    }

    private ManagedChannel channel(String name) throws IOException {
        var peer = NettyChannelBuilder.forAddress("localhost", app.getBean(Server.class).getPort())
                .sslContext(GrpcSslContexts.forClient().trustManager(file("ca.crt"))
                        .keyManager(file(name + ".crt"), file(name + ".key")).build()).build();
        channels.add(peer);
        return peer;
    }

    private void stop() {
        channels.forEach(ManagedChannel::shutdownNow);
        channels.clear();
        if (app != null) app.close();
    }

    @AfterAll
    void shutdown() {
        stop();
        if (peers != null) peers.shutdownNow();
    }

    private class Scope extends StudyAuthorizationGrpc.StudyAuthorizationImplBase {
        @Override public void resolveStudyScope(ResolveStudyScopeRequest request,
                                               StreamObserver<AuthorizedStudyScope> reply) {
            var op = request.getOperation();
            if (!authorized.get() || (op != StudyOperation.ANALYSIS_READ && op != StudyOperation.ANALYSIS_WRITE)) {
                reply.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            reply.onNext(AuthorizedStudyScope.newBuilder().setOwnerAccountId(OWNER).setRevision(EXPECTED)
                    .setSynthetic(true).setStudyId(request.getAccess().getStudyId())
                    .setActivityCode("cafeteria").setState("Draft").build());
            reply.onCompleted();
        }
    }

    private class Rights extends SourceRightsGrpc.SourceRightsImplBase {
        @Override public void visibleSources(VisibleSourcesRequest request,
                                             StreamObserver<VisibleSourcesReply> reply) {
            var result = VisibleSourcesReply.newBuilder();
            if (visible.get() && request.getAccess().getExpected().equals(EXPECTED)) {
                result.addAllVisibleSourceIds(request.getSourceIdsList());
            }
            reply.onNext(result.build());
            reply.onCompleted();
        }
    }

    private static StudyAccess access(UUID study) {
        var actor = Actor.newBuilder().setAccountId(OWNER).setIssuer("synthetic").setSubject(OWNER)
                .setActive(true).setVerified(true).addRoles("STUDY_OWNER");
        return StudyAccess.newBuilder().setActor(actor).setStudyId(study.toString()).setExpected(EXPECTED).build();
    }

    private static AssessRequest assess(StudyAccess access, long evidenceVersion) {
        var id = UUID.fromString(access.getStudyId());
        var cut = new StudyCut(new StudyCut.Key(id, 1, evidenceVersion), Fixtures.CAFE, List.of());
        return AssessRequest.newBuilder().setAccess(access).setCutJson(JSON.writeValueAsString(cut)).build();
    }

    private static PlanRequest key(StudyAccess access) {
        return PlanRequest.newBuilder().setAccess(access).setStudyVersion(1).setEvidenceVersion(2).build();
    }

    private static DecisionRequest decision(StudyAccess access) {
        return DecisionRequest.newBuilder().setPlan(key(access)).setExpectedRevision(1).setTopic("CUSTOMERS")
                .setAction(DecisionRequest.Action.ACCEPT).build();
    }

    private static void rejected(Status.Code code, Runnable call) {
        var failure = assertThrows(StatusRuntimeException.class, call::run);
        assertThat(failure.getStatus().getCode()).isEqualTo(code);
    }

    @Test
    void reportSnapshotIsPrivateAndTracksOnlyCommittedRevisions() throws IOException {
        var access = access(UUID.randomUUID());
        rejected(Status.Code.NOT_FOUND, () -> reports.getSnapshot(access));
        var input = assess(access, 2);
        gateway.assess(input);
        var initial = JSON.readTree(reports.getSnapshot(access).getSnapshotJson());
        assertThat(initial.at("/study/id").asString()).isEqualTo(access.getStudyId());
        assertThat(initial.at("/study/ownerAccountId").asString()).isEqualTo(OWNER);
        assertThat(initial.at("/geographicCoverage").asString()).isEqualTo("SYNTHETIC");
        assertThat(initial.at("/study/cut/evidenceVersion").asLong()).isEqualTo(2);
        assertThat(initial.at("/findings/GAPS/0/kind").asString()).isEqualTo("INTERPRETATION");
        assertThat(initial.at("/findings/GAPS/0/sample").isNull()).isTrue();
        assertThat(initial.at("/findings/SURVEYS").isMissingNode()).isTrue();
        gateway.assess(input);
        assertThat(JSON.readTree(reports.getSnapshot(access).getSnapshotJson())).isEqualTo(initial);
        gateway.decide(decision(access));
        var next = JSON.readTree(reports.getSnapshot(access).getSnapshotJson());
        assertThat(next.at("/study/cut/snapshotId")).isNotEqualTo(initial.at("/study/cut/snapshotId"));
        assertThat(Instant.parse(next.at("/study/cut/cutoff").asString()))
                .isAfter(Instant.parse(initial.at("/study/cut/cutoff").asString()));
        stop();
        launch();
        assertThat(JSON.readTree(reports.getSnapshot(access).getSnapshotJson())).isEqualTo(next);
    }

    @Test
    void snapshotAndGapWorkloadsAreNotInterchangeable() throws IOException {
        var access = access(UUID.randomUUID());
        gateway.assess(assess(access, 2));
        var accounts = AnalysisSnapshotsGrpc.newBlockingStub(channel("accounts"));
        var reportCommands = GapAnalysisGrpc.newBlockingStub(channel("reports"));
        rejected(Status.Code.UNAUTHENTICATED, () -> accounts.getSnapshot(access));
        rejected(Status.Code.UNAUTHENTICATED, () -> reportCommands.getPlan(key(access)));
        rejected(Status.Code.UNAUTHENTICATED, () -> reportCommands.decide(decision(access)));
        var other = access.toBuilder().setActor(access.getActor().toBuilder()
                .setAccountId(UUID.randomUUID().toString())).build();
        rejected(Status.Code.NOT_FOUND, () -> reports.getSnapshot(other));
        var stale = access.toBuilder().setExpected(EXPECTED.toBuilder().setControlEpoch(999)).build();
        rejected(Status.Code.FAILED_PRECONDITION, () -> reports.getSnapshot(stale));
    }

    @Test
    void restartPreservesPlanAndDecisionAndBlocksStaleWriters() throws IOException {
        var access = access(UUID.randomUUID());
        var input = assess(access, 2);
        assertThat(gateway.assess(input)).isEqualTo(gateway.assess(input));
        assertThat(gateway.getPlan(key(access)).getSuggestedSurveyJson()).isEmpty();
        var updated = gateway.decide(decision(access));
        var draft = JSON.readTree(updated.getSuggestedSurveyJson());
        assertThat(draft.get("questions").size()).isEqualTo(2);
        assertThat(draft.at("/questions/0/options/0").asString()).isEqualTo("Ninguna");
        assertThat(draft.at("/recruitment/responseTarget").isNull()).isTrue();
        stop();
        launch();
        assertThat(gateway.getPlan(key(access))).isEqualTo(updated);
        gateway.assess(assess(access, 3));
        assertThat(gateway.getPlan(key(access)).getSuggestedSurveyJson()).isEmpty();
        rejected(Status.Code.FAILED_PRECONDITION, () -> gateway.assess(input));
        assertThat(JSON.readTree(gateway.getPlan(key(access)).getPlanJson()).get("superseded").asBoolean()).isTrue();
    }

    @Test
    void rejectsWrongWorkloadsInvalidCutsAndForeignOwners() throws IOException {
        var access = access(UUID.randomUUID());
        var request = assess(access, 2);
        var other = GapAnalysisGrpc.newBlockingStub(channel("surveys"));
        rejected(Status.Code.UNAUTHENTICATED, () -> other.assess(request));
        rejected(Status.Code.INVALID_ARGUMENT, () -> gateway.assess(request.toBuilder().setCutJson("{}").build()));
        rejected(Status.Code.INVALID_ARGUMENT, () -> gateway.assess(request.toBuilder()
                .setAccess(access.toBuilder().clearExpected()).build()));
        gateway.assess(request);
        var foreign = access.toBuilder().setActor(access.getActor().toBuilder()
                .setAccountId(UUID.randomUUID().toString())).build();
        rejected(Status.Code.NOT_FOUND, () -> gateway.getPlan(key(foreign)));
        var stale = access.toBuilder().setExpected(EXPECTED.toBuilder().setControlEpoch(999)).build();
        rejected(Status.Code.FAILED_PRECONDITION, () -> gateway.assess(request.toBuilder().setAccess(stale).build()));
    }

    @Test
    void revocationBlocksOwnerAndRollsBackMutation() {
        var access = access(Fixtures.STUDY);
        var cut = Fixtures.cut(Fixtures.observation(1, StudyCut.Topic.PRODUCTS, true, false, null));
        var input = assess(access, 2).toBuilder().setCutJson(JSON.writeValueAsString(cut)).build();
        var old = gateway.assess(input);
        try {
            visible.set(false);
            rejected(Status.Code.NOT_FOUND, () -> gateway.decide(decision(access)));
            rejected(Status.Code.NOT_FOUND, () -> gateway.getPlan(key(access)));
            rejected(Status.Code.NOT_FOUND, () -> reports.getSnapshot(access));
            visible.set(true);
            authorized.set(false);
            rejected(Status.Code.NOT_FOUND, () -> gateway.getPlan(key(access)));
            rejected(Status.Code.NOT_FOUND, () -> reports.getSnapshot(access));
        } finally {
            authorized.set(true);
            visible.set(true);
        }
        assertThat(gateway.getPlan(key(access))).isEqualTo(old);
    }

    @Test
    void exactlyOneConcurrentDecisionSurvives() throws Exception {
        var access = access(UUID.randomUUID());
        gateway.assess(assess(access, 2));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var attempts = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 12; i++) {
                attempts.add(pool.submit(() -> {
                    try {
                        gateway.decide(decision(access));
                        return "ACCEPTED";
                    } catch (StatusRuntimeException failure) {
                        return failure.getStatus().getCode().name();
                    }
                }));
            }
            var results = new ArrayList<String>();
            for (var attempt : attempts) results.add(attempt.get(10, TimeUnit.SECONDS));
            assertThat(results).containsOnly("ACCEPTED", "FAILED_PRECONDITION")
                    .filteredOn("ACCEPTED"::equals).hasSize(1);
        }
        assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                "SELECT count(*) FROM analysis.plan WHERE study_id = ?", Integer.class,
                UUID.fromString(access.getStudyId()))).isEqualTo(2);
    }

    @Tag("load")
    @Test
    void boundedOwnerReads() throws Exception {
        var access = access(UUID.randomUUID());
        var original = gateway.assess(assess(access, 2));
        var elapsed = new ArrayList<Long>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int wave = 0; wave < 25; wave++) {
                var results = new ArrayList<java.util.concurrent.Future<Long>>();
                for (int n = 0; n < 4; n++) {
                    results.add(pool.submit(() -> {
                        long start = System.nanoTime();
                        assertThat(gateway.withDeadlineAfter(3, TimeUnit.SECONDS).getPlan(key(access)))
                                .isEqualTo(original);
                        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    }));
                }
                for (var result : results) elapsed.add(result.get(5, TimeUnit.SECONDS));
                Thread.sleep(100);
            }
        }
        elapsed.sort(Long::compare);
        System.out.println("Analysis local mTLS requests=" + elapsed.size() + " p95_ms=" + elapsed.get(94));
        assertThat(elapsed).hasSize(100);
        assertThat(elapsed.get(94)).isLessThan(2000L);
    }
}
