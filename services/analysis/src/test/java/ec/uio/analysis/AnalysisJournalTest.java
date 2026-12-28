package ec.uio.analysis;

import ec.uio.analysis.adapters.out.AnalysisJournal;
import ec.uio.analysis.adapters.out.AnalysisJournal.Authorization;
import ec.uio.analysis.application.GapAssessments.PrivateResourceNotFound;
import ec.uio.analysis.domain.GapAssessment.Decision;
import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Coverage;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("postgres")
class AnalysisJournalTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-30T12:00:00Z"), ZoneOffset.UTC);
    private static final DriverManagerDataSource DB = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:" + System.getenv("ANALYSIS_TEST_PORT") + "/analysis_db",
            "postgres", System.getenv("POSTGRES_PASSWORD"));
    private final UUID study = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final Context context = new Context("Demand", null, "cafeteria", "Quito", Coverage.SYNTHETIC);
    private final StudyCut cut = new StudyCut(new Key(study, 1, 1), context, List.of());
    private final Decision accept = new Decision(owner, CLOCK.instant(), State.ACCEPTED, null, null, null);
    private final Authorization writer = authorize(owner, true);
    private final Authorization reader = authorize(owner, false);

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB).load().migrate();
    }

    private static AnalysisJournal journal() {
        return new AnalysisJournal(new JdbcTemplate(DB),
                new TransactionTemplate(new DataSourceTransactionManager(DB)), CLOCK);
    }

    private Authorization authorize(UUID actor, boolean write) {
        return new Authorization(study, actor, 1, "cafeteria", true, write, checked -> {
            assertEquals(owner, actor);
            assertEquals(study, checked.key().studyId());
            assertEquals(context, checked.context());
        });
    }

    @Test
    void decisionsSurviveReopeningAndDuplicateAssessment() {
        var first = journal().assess(writer, cut);
        var revised = journal().decide(writer, cut.key(), 1, Topic.CUSTOMERS, accept);
        assertTrue(first.cutoff().isBefore(revised.cutoff()));
        assertEquals(2, revised.plan().revision());
        assertEquals(revised, journal().assess(writer, cut));
        assertEquals(revised, journal().read(reader, cut.key()));
    }

    @Test
    void revokedRightsRollbackDecisionAndSupersessionAndBlockHistory() {
        var first = journal().assess(writer, cut);
        var revoked = new Authorization(study, owner, 1, "cafeteria", true, true,
                checked -> { throw new SecurityException("REVOKED"); });
        var next = new StudyCut(new Key(study, 1, 2), context, List.of());
        assertThrows(SecurityException.class, () -> journal().decide(revoked, cut.key(), 1, Topic.CUSTOMERS, accept));
        assertThrows(SecurityException.class, () -> journal().assess(revoked, next));
        assertThrows(SecurityException.class, () -> journal().read(revoked, cut.key()));
        assertEquals(first, journal().read(reader, null));
        assertFalse(journal().read(reader, cut.key()).plan().superseded());
    }

    @Test
    void onlyNewerKeysCanSupersedeHistory() {
        journal().assess(writer, cut);
        var changed = new Context("Changed", null, "cafeteria", "Quito", Coverage.SYNTHETIC);
        assertThrows(IllegalStateException.class, () -> journal().assess(writer,
                new StudyCut(cut.key(), changed, List.of())));
        var next = journal().assess(writer, new StudyCut(new Key(study, 1, 2), context, List.of()));
        assertTrue(journal().read(reader, cut.key()).plan().superseded());
        assertThrows(IllegalStateException.class, () -> journal().assess(writer, cut));
        assertThrows(IllegalStateException.class, () -> journal().decide(writer, cut.key(), 1, Topic.CUSTOMERS, accept));
        assertEquals(next, journal().read(reader, null));
    }

    @Test
    void hidesUnknownAndForeignStudiesAndRejectsReadOnlyDecisions() {
        assertThrows(PrivateResourceNotFound.class, () -> journal().read(reader, null));
        var first = journal().assess(writer, cut);
        assertThrows(PrivateResourceNotFound.class, () -> journal().read(authorize(UUID.randomUUID(), false), null));
        assertThrows(PrivateResourceNotFound.class, () -> journal().read(reader, new Key(UUID.randomUUID(), 1, 1)));
        assertThrows(PrivateResourceNotFound.class, () -> journal().decide(reader, cut.key(), 1, Topic.CUSTOMERS, accept));
        assertEquals(first, journal().read(reader, null));
    }

    @Test
    void concurrentInstancesCanCommitOnlyOneDecisionAtTheExpectedRevision() throws Exception {
        journal().assess(writer, cut);
        var start = new CountDownLatch(1);
        Callable<Integer> attempt = () -> {
            start.await();
            try {
                journal().decide(writer, cut.key(), 1, Topic.CUSTOMERS, accept);
                return 1;
            } catch (IllegalStateException stale) {
                assertEquals("STALE_ASSESSMENT", stale.getMessage());
                return 0;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(attempt);
            var right = pool.submit(attempt);
            start.countDown();
            assertEquals(1, left.get() + right.get());
        }
        assertEquals(2, journal().read(reader, null).plan().revision());
    }
}
