package ec.uio.audit.runtime;

import com.google.protobuf.UnknownFieldSet;
import ec.uio.audit.application.RestoreGate;
import ec.uio.audit.application.SuppressionJournal;
import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.Retention.Owner;
import ec.uio.contracts.audit.v1.AuditRetentionGrpc;
import ec.uio.contracts.audit.v1.AuditRetentionGrpc.AuditRetentionBlockingStub;
import ec.uio.contracts.audit.v1.Expiry;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import ec.uio.contracts.audit.v1.Receipt;
import ec.uio.contracts.audit.v1.Restriction;
import ec.uio.contracts.audit.v1.Scope;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("postgres")
class PostgresTest {
    private static final List<ManagedChannel> CHANNELS = new ArrayList<>();
    private static final Path TLS = Path.of(System.getenv("UIO_AUDIT_TLS_DIR"));
    private static Server second;
    private static int port;

    @BeforeAll static void start() throws Exception {
        port = Integer.parseInt(System.getenv("UIO_TEST_PORT"));
        second = new AuditServer().server(AuditServer.stores(false));
    }

    @AfterAll static void stop() {
        CHANNELS.forEach(ManagedChannel::shutdownNow);
        if (second != null) second.shutdownNow();
    }

    private static AuditRetentionBlockingStub client(String name, int target) throws Exception {
        var credentials = TlsChannelCredentials.newBuilder().trustManager(TLS.resolve("ca.crt").toFile())
                .keyManager(TLS.resolve(name + ".crt").toFile(), TLS.resolve(name + ".key").toFile()).build();
        var channel = Grpc.newChannelBuilderForAddress("127.0.0.1", target, credentials).build();
        CHANNELS.add(channel);
        return AuditRetentionGrpc.newBlockingStub(channel);
    }

    private static void denied(Status.Code code, Runnable action) {
        assertEquals(code, assertThrows(StatusRuntimeException.class, action::run).getStatus().getCode());
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static Fact fact() {
        return Fact.newBuilder().setEventId(id()).setActorId(id()).setResourceKind("STUDY")
                .setResourceId(id()).setEnvironment("LOCAL").setAction("READ").setResult("SUCCESS")
                .setOccurredAt(Instant.now().toString()).setCorrelationId(id()).build();
    }

    @Test void mtlsAndFreshResourceGrantEnforcePrivateReads() throws Exception {
        var ms1 = client("accounts", port);
        var ms2 = client("studies", second.getPort());
        var other = client("other", port);
        var unknownCa = client("unknown", port);
        Fact event = fact();
        denied(Status.Code.UNAUTHENTICATED, () -> other.append(event));
        assertThrows(StatusRuntimeException.class, () -> unknownCa.withDeadlineAfter(4, TimeUnit.SECONDS).append(event));
        ms2.append(event);
        ms2.append(event);
        var grant = Grant.newBuilder().setReaderId(id()).setResourceKind("STUDY").setResourceId(event.getResourceId())
                .setEnvironment("LOCAL").setEventId(event.getEventId()).setActive(true).setVerified(true)
                .setAuditRead(true).setValidFrom(Instant.now().minusSeconds(1).toString())
                .setValidUntil(Instant.now().plusSeconds(45).toString()).build();
        assertEquals(event, ms1.read(grant));
        denied(Status.Code.NOT_FOUND, () -> ms2.read(grant));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setAuditRead(false).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setActive(false).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setVerified(false).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setResourceKind("REPORT").build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setEnvironment("DEV").build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder()
                .setValidUntil(Instant.now().plusSeconds(61).toString()).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setResourceId(id()).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder().setEventId(id()).build()));
        denied(Status.Code.NOT_FOUND, () -> ms1.read(grant.toBuilder()
                .setValidUntil(Instant.now().minusMillis(5).toString()).build()));
        denied(Status.Code.FAILED_PRECONDITION, () -> ms1.append(event));
        denied(Status.Code.FAILED_PRECONDITION, () -> ms2.append(event.toBuilder().setResult("FAILED").build()));
        denied(Status.Code.INVALID_ARGUMENT, () -> ms2.append(event.toBuilder().setEnvironment("QA").build()));
        var unknown = UnknownFieldSet.newBuilder().mergeVarintField(99, 10).build();
        denied(Status.Code.INVALID_ARGUMENT, () -> ms2.append(event.toBuilder().setUnknownFields(unknown).build()));
    }

    private static Restriction plan() {
        var scope = Scope.newBuilder().setStudyRef(id()).setEnvironment("LOCAL").setRequestId(id()).setEpoch(1);
        Instant now = Instant.now();
        return Restriction.newBuilder().setScope(scope).addOwners("MS_03").setFenced(true).setRestricted(true)
                .setConfirmedAt(now.toString()).setValidUntil(now.plusSeconds(45).toString())
                .setBackupsExpire(now.plusSeconds(1).toString()).setDeadline(now.plusSeconds(600).toString())
                .setSuppressionExpires(now.plusSeconds(3600).toString()).build();
    }

    @Test void independentSuppressionSurvivesRestartAndBlocksStaleAdmission() throws Exception {
        var ms2 = client("studies", port);
        var ms3 = client("geography", second.getPort());
        var custodian = client("backup", port);
        var plan = plan();
        var scope = plan.getScope();
        denied(Status.Code.NOT_FOUND, () -> ms3.plan(plan));
        ms2.plan(plan);
        ms2.plan(plan);
        assertEquals(List.of("MS_03"), ms2.status(scope).getPendingList());
        var receipt = Receipt.newBuilder().setScope(scope).setOwner("MS_03")
                .setCompletedAt(Instant.now().toString()).build();
        denied(Status.Code.NOT_FOUND, () -> ms2.acknowledge(receipt));
        ms3.acknowledge(receipt);
        ms3.acknowledge(receipt);
        assertFalse(ms2.status(scope).getComplete());
        long delay = Instant.parse(plan.getBackupsExpire()).toEpochMilli() - Instant.now().toEpochMilli();
        Thread.sleep(Math.max(0, delay + 10));
        var expiry = Expiry.newBuilder().setScope(scope).setVerifiedAt(Instant.now().toString()).build();
        denied(Status.Code.NOT_FOUND, () -> ms3.confirmExpiry(expiry));
        custodian.confirmExpiry(expiry);
        assertTrue(ms2.status(scope).getComplete());
        var reopened = AuditServer.stores(false)[1];
        var backup = new RestoreGate.Backup(UUID.randomUUID(), Environment.LOCAL, Instant.now().plusSeconds(600));
        reopened.execute((view, at) -> {
            var gate = RestoreGate.begin(backup, view.journal, Clock.systemUTC());
            var snapshot = view.journal.snapshot();
            assertFalse(gate.canResume(null));
            assertFalse(gate.canResume(proof(gate, backup, snapshot)));
            for (var suppression : snapshot.entries().values()) {
                for (Owner owner : suppression.affected()) {
                    gate.reapply(new RestoreGate.Reapplication(gate.restoreId(), suppression.scope(), owner, Instant.now()));
                }
            }
            assertTrue(gate.canResume(proof(gate, backup, snapshot)));
            assertFalse(gate.canResume(proof(gate, backup,
                    new SuppressionJournal(Environment.LOCAL).snapshot())));
            return null;
        });
    }

    private static RestoreGate.Verification proof(RestoreGate gate, RestoreGate.Backup backup,
                                                   SuppressionJournal.Snapshot checkpoint) {
        return new RestoreGate.Verification(gate.restoreId(), backup.backupId(), checkpoint,
                true, true, Instant.now(), Instant.now().plusSeconds(10));
    }

    @Test void rowMutationTruncationAndIncorrectIntegrityKeyFailClosed() throws Exception {
        var ms2 = client("studies", port);
        ms2.append(fact());
        var db = AuditServer.database("UIO_AUDIT", "retention_db");
        try (var connection = db.getConnection(); var sql = connection.createStatement()) {
            assertThrows(SQLException.class, () -> sql.execute("UPDATE ms10_entry SET tag = tag"));
            assertThrows(SQLException.class, () -> sql.execute("TRUNCATE ms10_entry"));
        }
        byte[] key = Files.readAllBytes(Path.of(System.getenv("UIO_AUDIT_KEY_FILE")));
        key[0] ^= 1;
        var wrong = new Journal(Journal.Stream.AUDIT, db, key, Clock.systemUTC());
        assertThrows(Journal.Unavailable.class, () -> wrong.execute((view, at) -> null));
    }

    @Test void boundedTwoInstanceLoad() throws Exception {
        var first = client("studies", port);
        var other = client("studies", second.getPort());
        var events = java.util.stream.IntStream.range(0, 25).mapToObj(i -> fact()).toList();
        var db = AuditServer.database("UIO_AUDIT", "retention_db");
        long before = size(db);
        long start = System.nanoTime();
        var times = new long[100];
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = java.util.stream.IntStream.range(0, times.length).mapToObj(i -> pool.submit(() -> {
                var client = i % 2 == 0 ? first : other;
                long sent = System.nanoTime();
                client.withDeadlineAfter(8, TimeUnit.SECONDS).append(events.get(i % events.size()));
                times[i] = System.nanoTime() - sent;
            })).toList();
            for (var task : tasks) task.get();
        }
        long elapsed = System.nanoTime() - start;
        assertEquals(before + events.size(), size(db));
        Arrays.sort(times);
        Path report = Path.of("build/reports/dispatch.json");
        Files.createDirectories(report.getParent());
        Files.writeString(report, "{\"requests\":100,\"workers\":4,\"instances\":2,\"stored\":25,"
                + "\"elapsedMs\":" + elapsed / 1_000_000 + ",\"p95Ms\":" + times[94] / 1_000_000 + "}");
    }

    private static long size(javax.sql.DataSource db) throws SQLException {
        try (var c = db.getConnection(); var q = c.createStatement();
             var rows = q.executeQuery("SELECT count(*) FROM ms10_entry")) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
