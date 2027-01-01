package ec.uio.studies;

import ec.uio.studies.adapters.out.JdbcStudyStore;
import ec.uio.studies.adapters.out.SyntheticScopeCatalog;
import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.application.StudyStore;
import ec.uio.studies.domain.StudyCommand;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("postgres")
class StudyPostgresTest {
    @Test void upgradesPersistsSerializesAndRollsBackWithoutPartialRecords() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("STUDIES_TEST_DB_URL"),
                System.getenv().getOrDefault("STUDIES_TEST_DB_USER", System.getenv("TEST_DB_USER")),
                System.getenv().getOrDefault("STUDIES_TEST_DB_PASSWORD", System.getenv("TEST_DB_PASSWORD")));
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).startsWith("uio_studies_test_");
        assertThat(Flyway.configure().dataSource(source).target("1").load().migrate().migrationsExecuted).isEqualTo(1);
        jdbc.execute("CREATE TABLE studies.migration_sentinel (value TEXT)");
        jdbc.update("INSERT INTO studies.migration_sentinel VALUES ('synthetic existing data')");
        assertThat(Flyway.configure().dataSource(source).target("4").load().migrate().migrationsExecuted).isEqualTo(3);
        UUID legacyStudy = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO studies.study (id, owner_account_id, state, business_idea, objective,
                    geographic_reference, geographic_version, coverage, geographic_status, synthetic,
                    proposed_audience, audience_status, created_at)
                VALUES (?, ?, 'Draft', 'Synthetic cafe', 'Check migration', 'synthetic:quito-pilot', 1,
                    'Synthetic fixture', 'SYNTHETIC_UNVERIFIED', true, '', 'UNKNOWN', now())
                """, legacyStudy, UUID.randomUUID());
        var flyway = Flyway.configure().dataSource(source).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT study_version FROM studies.study WHERE id = ?", Long.class, legacyStudy))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT control_epoch FROM studies.study WHERE id = ?", Long.class, legacyStudy))
                .isEqualTo(1L);
        var legacyReference = jdbc.queryForObject(
                "SELECT geographic_reference FROM studies.study WHERE id = ?", String.class, legacyStudy);
        var legacyVersion = jdbc.queryForObject(
                "SELECT geographic_version FROM studies.study WHERE id = ?", Integer.class, legacyStudy);
        assertThat(new SyntheticScopeCatalog().resolve(legacyReference, legacyVersion).maxRadiusM()).isEqualTo(500);
        jdbc.update("DELETE FROM studies.study WHERE id = ?", legacyStudy);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();
        assertThat(jdbc.queryForObject("SELECT value FROM studies.migration_sentinel", String.class)).isEqualTo("synthetic existing data");
        var store = new JdbcStudyStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(source)), "test");
        var useCase = new CreateStudy(new SyntheticScopeCatalog(), store);
        UUID owner = UUID.randomUUID();
        var command = command(owner, "concurrent", "Coffee shop");
        try (var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                start.await(); return useCase.create(command);
            })).toList();
            start.countDown();
            var results = new java.util.ArrayList<StudyStore.Result>();
            for (var future : futures) results.add(future.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(results.stream().map(r -> r.study().id()).distinct().count()).isEqualTo(1);
            assertThat(results.stream().filter(r -> !r.replayed()).count()).isEqualTo(1);
            assertThat(results.getFirst().study().audienceStatus()).isEqualTo("UNKNOWN");
            assertThat(new CreateStudy(new SyntheticScopeCatalog(), new JdbcStudyStore(jdbc,
                    new TransactionTemplate(new DataSourceTransactionManager(source)), "test")).create(command).study())
                    .isEqualTo(results.getFirst().study());
        }
        assertThatThrownBy(() -> useCase.create(command(owner, "concurrent", "Different")))
                .isInstanceOf(StudyStore.IdempotencyConflict.class);
        assertCounts(jdbc, 1);
        var other = useCase.create(command(UUID.randomUUID(), "concurrent", "Coffee shop"));
        assertThat(other.study().ownerAccountId()).isNotEqualTo(owner);
        assertCounts(jdbc, 2);
        // Competing contents under one key: exactly one commits, the other conflicts.
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var futures = IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                start.await();
                try { useCase.create(command(owner, "race", "Idea " + i)); return "created"; }
                catch (StudyStore.IdempotencyConflict error) { return "conflict"; }
            })).toList();
            start.countDown();
            assertThat(java.util.List.of(futures.get(0).get(), futures.get(1).get())).containsExactlyInAnyOrder("created", "conflict");
        }
        assertCounts(jdbc, 3);
        jdbc.execute("""
                CREATE FUNCTION studies.fail_outbox() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'synthetic rollback test'; END $$
                """);
        jdbc.execute("CREATE TRIGGER fail_outbox BEFORE INSERT ON studies.outbox FOR EACH ROW EXECUTE FUNCTION studies.fail_outbox()");
        assertThatThrownBy(() -> useCase.create(command(owner, "rollback", "Idea")))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertCounts(jdbc, 3);
        jdbc.execute("DROP TRIGGER fail_outbox ON studies.outbox");
        assertThat(useCase.create(command(owner, "rollback", "Idea")).replayed()).isFalse();
        assertCounts(jdbc, 4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM studies.outbox WHERE published_at IS NOT NULL", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM studies.outbox WHERE payload->'study'->>'state' = 'Draft'", Integer.class)).isEqualTo(4);

        var area = new ec.uio.studies.domain.StudyLocation(-0.2, -78.5, 750);
        var selected = new StudyCommand(owner, "owner-area", "Cafe", "Compare", "owner:quito", 1, "", UUID.randomUUID(), area);
        var persisted = useCase.create(selected);
        assertThat(persisted.study().synthetic()).isFalse();
        assertThat(useCase.create(selected).replayed()).isTrue();
        var moved = new StudyCommand(owner, "owner-area", "Cafe", "Compare", "owner:quito", 1, "", UUID.randomUUID(),
                new ec.uio.studies.domain.StudyLocation(-0.21, -78.5, 750));
        assertThatThrownBy(() -> useCase.create(moved)).isInstanceOf(StudyStore.IdempotencyConflict.class);
        assertThat(jdbc.queryForObject("SELECT radius_m FROM studies.study WHERE id = ?", Integer.class,
                persisted.study().id())).isEqualTo(750);
        assertCounts(jdbc, 5);
    }
    private static StudyCommand command(UUID owner, String key, String idea) {
        return new StudyCommand(owner, key, idea, "Assess competition", "synthetic:quito-pilot", 1, "", UUID.randomUUID());
    }
    private static void assertCounts(JdbcTemplate jdbc, int expected) {
        for (String table : java.util.List.of("study", "idempotency_receipt", "outbox")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM studies." + table, Integer.class)).isEqualTo(expected);
        }
    }
}
