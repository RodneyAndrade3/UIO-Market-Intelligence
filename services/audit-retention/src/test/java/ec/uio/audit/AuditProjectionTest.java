package ec.uio.audit;

import ec.uio.audit.application.AuditProjection;
import ec.uio.audit.application.AuditProjection.Reader;
import ec.uio.audit.domain.AuditEntry;
import ec.uio.audit.domain.AuditEntry.Action;
import ec.uio.audit.domain.AuditEntry.Kind;
import ec.uio.audit.domain.AuditEntry.Resource;
import ec.uio.audit.domain.AuditEntry.Result;
import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.OperationalSignal;
import ec.uio.audit.domain.OperationalSignal.Status;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static ec.uio.audit.domain.Environment.DEV;
import static ec.uio.audit.domain.Environment.QA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AuditProjectionTest {
    private final TestClock clock = new TestClock();
    private final Instant now = clock.instant();
    private final Instant end = now.plusSeconds(1);
    private final UUID actor = UUID.randomUUID();
    private final UUID viewer = UUID.randomUUID();
    private final UUID event = UUID.randomUUID();
    private final Resource resource = new Resource(Kind.STUDY, UUID.randomUUID());
    private final AuditProjection projection = new AuditProjection(DEV, clock);
    private final Reader reader = new Reader(viewer, true, true, true, DEV, resource, now, end);

    private AuditEntry entry(UUID id, Action action, Environment environment, Instant at) {
        return new AuditEntry(id, actor, action, resource, environment, Result.SUCCESS, at, id);
    }

    @Test void identicalProjectionIsIdempotentAndConflictPreservesFirstFact() {
        AuditEntry fact = entry(event, Action.PROVIDER_CALL, DEV, now);
        projection.append(fact);
        projection.append(fact);
        assertThrows(IllegalStateException.class, () -> projection.append(entry(event, Action.MODEL_CALL, DEV, now)));
        assertThrows(IllegalArgumentException.class, () -> projection.append(entry(event, Action.READ, QA, now)));
        assertThrows(IllegalArgumentException.class, () -> projection.append(entry(event, Action.READ, DEV, end)));
        assertThrows(NullPointerException.class, () -> entry(null, Action.READ, DEV, now));
        assertEquals(fact, projection.read(reader, event));
        assertEquals(List.of(UUID.class, UUID.class, Action.class, Resource.class, Environment.class,
                Result.class, Instant.class, UUID.class), fields(AuditEntry.class));
        assertEquals(List.of(Kind.class, UUID.class), fields(Resource.class));
    }

    @Test void readsRequireSpecificFreshGrantAndConcealExistence() {
        projection.append(entry(event, Action.READ, DEV, now));
        String missing = assertThrows(SecurityException.class, () -> projection.read(reader, UUID.randomUUID())).getMessage();
        assertThrows(SecurityException.class, () -> projection.read(null, event));
        for (Reader denied : List.of(
                new Reader(null, true, true, true, DEV, resource, now, end),
                new Reader(viewer, false, true, true, DEV, resource, now, end),
                new Reader(viewer, true, false, true, DEV, resource, now, end),
                new Reader(viewer, true, true, false, DEV, resource, now, end),
                new Reader(viewer, true, true, true, QA, resource, now, end),
                new Reader(viewer, true, true, true, DEV, new Resource(Kind.REPORT, resource.id()), now, end),
                new Reader(viewer, true, true, true, DEV, new Resource(Kind.STUDY, UUID.randomUUID()), now, end),
                new Reader(viewer, true, true, true, DEV, resource, end, end),
                new Reader(viewer, true, true, true, DEV, resource, now, null))) {
            assertEquals(missing, assertThrows(SecurityException.class, () -> projection.read(denied, event)).getMessage());
        }
        clock.advance(1);
        assertThrows(SecurityException.class, () -> projection.read(reader, event));
    }

    @Test void operationalSignalCarriesOnlyStatusAndRetryMetadata() {
        var signal = new OperationalSignal(DEV, Status.RESTORE_BLOCKED, clock, 300);
        var payload = signal.payload();
        assertEquals("uio/dev/ms-10/operational/v1", signal.topic());
        assertNotEquals(signal.topic(), new OperationalSignal(QA, Status.HEALTHY, clock, 1).topic());
        assertEquals(1, signal.qos());
        assertFalse(signal.retained());
        assertEquals(List.of(UUID.class, Status.class, Instant.class), fields(payload.getClass()));
        assertEquals(300, signal.remainingSeconds());
        clock.advance(299);
        assertEquals(payload, signal.payload());
        assertEquals(1, signal.remainingSeconds());
        clock.advance(1);
        assertThrows(IllegalStateException.class, signal::remainingSeconds);
        assertThrows(IllegalArgumentException.class, () -> new OperationalSignal(DEV, Status.HEALTHY, clock, 0));
        assertThrows(IllegalArgumentException.class, () -> new OperationalSignal(DEV, Status.HEALTHY, clock, 301));
    }

    @Test void boundedParallelRedeliveryPreservesEveryFact() throws Exception {
        var facts = IntStream.range(0, 512).mapToObj(i -> entry(UUID.randomUUID(), Action.MODEL_CALL, DEV, now)).toList();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var attempts = IntStream.range(0, 2048).mapToObj(i -> pool.submit(() -> {
                AuditEntry fact = facts.get(i % facts.size());
                projection.append(fact);
                assertEquals(fact, projection.read(reader, fact.eventId()));
            })).toList();
            for (var attempt : attempts) attempt.get();
        }
        for (var fact : facts) assertEquals(fact, projection.read(reader, fact.eventId()));
    }

    private static List<Class<?>> fields(Class<?> type) {
        return Arrays.stream(type.getRecordComponents()).map(java.lang.reflect.RecordComponent::getType).toList();
    }
}
