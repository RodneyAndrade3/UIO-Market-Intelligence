package ec.uio.reports;

import ec.uio.reports.application.ReportStore;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.Note;
import ec.uio.reports.domain.Report.PrivateResourceNotFound;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Study;
import ec.uio.reports.domain.StudySnapshot.Topic;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("postgres")
class ReportStoreTest {
    private static final DriverManagerDataSource DB = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:" + System.getenv("REPORTS_TEST_PORT") + "/reports_test",
            "reports_tester", System.getenv("REPORTS_TEST_PASSWORD"));
    private final Actor actor = new Actor(randomUUID(), true, true, true);
    private final Study study = new Study(randomUUID(), actor.accountId(), new Cut(randomUUID(), 1, 1, Instant.EPOCH));
    private final StudySnapshot snapshot = new StudySnapshot(study, "SYNTHETIC", List.of(), Map.of());

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB).load().migrate();
    }

    private static ReportStore store() {
        return new ReportStore(new JdbcTemplate(DB),
                new TransactionTemplate(new DataSourceTransactionManager(DB)), Clock.systemUTC());
    }

    private void verify() {
        assertEquals(study.ownerAccountId(), actor.accountId());
    }

    @Test
    void lastUsesCreationOrderThenRevisionAndPreservesHistoryAcrossInstances() {
        assertThrows(PrivateResourceNotFound.class, () -> store().last(actor, snapshot));
        var first = store().create(actor, snapshot, this::verify);
        var latest = store().create(actor, snapshot, this::verify);
        var notes = List.of(new Note(Topic.GAPS, "Prioridad del propietario"));
        store().edit(actor, snapshot, first.content().reportId(), first.expected(), notes, this::verify);
        assertEquals(latest, store().last(actor, snapshot));
        var next = store().edit(actor, snapshot, latest.content().reportId(), latest.expected(), notes, this::verify);
        assertEquals(next, store().last(actor, snapshot));
        assertEquals(latest, store().read(actor, snapshot, latest.content().reportId(), 1));
    }

    @Test
    void lastCannotDiscloseAnotherOwnerOrAnOlderCut() {
        var first = store().create(actor, snapshot, this::verify);
        var other = new Actor(randomUUID(), true, true, true);
        assertThrows(PrivateResourceNotFound.class, () -> store().last(other, snapshot));
        var newer = new Study(study.id(), actor.accountId(), new Cut(randomUUID(), 1, 2, Instant.EPOCH.plusSeconds(1)));
        var changed = new StudySnapshot(newer, "SYNTHETIC", List.of(), Map.of());
        assertThrows(PrivateResourceNotFound.class, () -> store().last(actor, changed));
        var current = store().create(actor, changed, this::verify);
        assertEquals(current, store().last(actor, changed));
        assertThrows(PrivateResourceNotFound.class, () -> store().last(actor, snapshot));
        assertThrows(PrivateResourceNotFound.class, () -> store().read(actor, snapshot, first.content().reportId(), 1));
        assertThrows(IllegalStateException.class, () -> store().create(actor, snapshot, this::verify));
    }

    @Test
    void finalRevocationRollsBackDraftAndApproval() {
        Runnable revoked = () -> { throw new SecurityException("REVOKED"); };
        assertThrows(SecurityException.class, () -> store().create(actor, snapshot, revoked));
        assertThrows(PrivateResourceNotFound.class, () -> store().last(actor, snapshot));
        var draft = store().create(actor, snapshot, this::verify);
        assertThrows(SecurityException.class, () -> store().review(actor, snapshot, draft.content().reportId(),
                draft.expected(), true, revoked));
        assertEquals(draft, store().last(actor, snapshot));
    }

    @Test
    void independentConnectionsCanApproveOnlyOnce() throws Exception {
        var draft = store().create(actor, snapshot, this::verify);
        var start = new CountDownLatch(1);
        Callable<Integer> approve = () -> {
            start.await();
            try {
                store().review(actor, snapshot, draft.content().reportId(), draft.expected(), true, this::verify);
                return 1;
            } catch (IllegalStateException duplicate) {
                assertEquals("ALREADY_REVIEWED", duplicate.getMessage());
                return 0;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(approve);
            var right = pool.submit(approve);
            start.countDown();
            assertEquals(1, left.get() + right.get());
        }
        assertEquals(draft.expected(), store().last(actor, snapshot).review().approved());
    }
}
