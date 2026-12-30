package ec.uio.prices;

import ec.uio.prices.adapters.out.JdbcPriceStore;
import ec.uio.prices.application.PriceService;
import ec.uio.prices.application.PriceStore;
import ec.uio.prices.domain.Price;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("postgres")
class PricePostgresTest {
    private static JdbcTemplate jdbc;
    private static PriceService service;
    private final UUID study = randomUUID();
    private final UUID command = randomUUID();
    private final UUID source = randomUUID();
    private final UUID shop = randomUUID();
    private final UUID evidence = randomUUID();

    @BeforeAll
    static void migrate() {
        String url = System.getenv("PRICES_TEST_DB_URL");
        if (url == null || !url.endsWith("/prices_db")) {
            throw new IllegalStateException("Set PRICES_TEST_DB_URL to a disposable prices_db");
        }
        var db = new DriverManagerDataSource(url, System.getenv("PRICES_TEST_DB_USER"),
                System.getenv("PRICES_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(db).cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(db);
        var store = new JdbcPriceStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(db)),
                JsonMapper.builder().build());
        service = new PriceService(store, Clock.fixed(Instant.parse("2026-12-06T12:00:00.123456789Z"), ZoneOffset.UTC));
    }

    @Test
    void mtlsSeparatesWritersAndReadersAndRetriesUseTheOriginalReceipt() throws Exception {
        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        new PriceRpcFixture().verify(jdbc, new TransactionTemplate(manager));
    }

    @Test
    void concurrentRetryReturnsOriginalReceiptAndConflictingPayloadDoesNotMutate() throws Exception {
        var batch = List.of(price(evidence, 2, "kg", "1.25"));
        Supplier<PriceStore.Receipt> apply = () -> service.apply(study, command, hash("a"), batch, ids -> ids, () -> { });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(apply::get);
            var two = pool.submit(apply::get);
            assertThat(one.get()).isEqualTo(two.get());
        }
        assertThatThrownBy(() -> service.apply(study, command, hash("b"), batch, ids -> ids, () -> { }))
                .isInstanceOf(PriceStore.Conflict.class);
        assertThatThrownBy(() -> service.apply(randomUUID(), command, hash("a"), batch, ids -> ids, () -> { }))
                .isInstanceOf(PriceStore.Conflict.class);
        assertThat(service.current(study)).hasSize(1);
        assertThat(service.current(randomUUID())).isEmpty();
    }

    @Test
    void replayRechecksScopeBeforeReturningTheStoredReceipt() {
        var batch = List.of(price(evidence, 2, "kg", "1.25"));
        var original = service.apply(study, command, hash("a"), batch, ids -> ids, () -> { });
        assertThatThrownBy(() -> service.apply(study, command, hash("a"), batch, ids -> ids, () -> {
            throw new IllegalStateException("STALE");
        })).hasMessage("STALE");
        assertThat(service.apply(study, command, hash("a"), batch, ids -> ids, () -> { })).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM prices.revision WHERE study_id = ?", Integer.class, study))
                .isOne();
    }

    @Test
    void revisionsKeepTheOriginalValueAndUnchangedBatchRowsAreNotRecounted() {
        var original = price(evidence, 2, "kg", "1.25");
        var unchanged = price(randomUUID(), 2, "g", "0");
        var first = service.apply(study, command, hash("a"), List.of(original, unchanged), ids -> ids, () -> { });
        var changed = price(evidence, 4, "kg", "2.75");
        var next = service.apply(study, randomUUID(), hash("b"), List.of(changed, unchanged), ids -> ids, () -> { });
        assertThat(next.prices().getFirst().priceId()).isEqualTo(first.prices().getFirst().priceId());
        assertThat(service.current(study)).hasSize(2).extracting(row -> row.price()).containsExactlyInAnyOrder(changed, unchanged);
        assertThat(jdbc.queryForList("""
                SELECT observation->>'amount' FROM prices.revision WHERE study_id = ? AND evidence_id = ?
                ORDER BY revision
                """, String.class, study, evidence)).containsExactly("1.25", "2.75");
        assertThatThrownBy(() -> service.apply(study, randomUUID(), hash("c"), List.of(original), ids -> ids, () -> { }))
                .hasMessage("INVALID_EVIDENCE_REVISION");
    }

    @Test
    void finalScopeChangeRollsBackBatchAndReceiptAndInvalidShopsCannotPublish() {
        var batch = List.of(price(evidence, 2, "kg", "2"), price(randomUUID(), 2, "g", "1"));
        assertThatThrownBy(() -> service.apply(study, command, hash("a"), batch, ids -> ids, () -> {
            throw new IllegalStateException("STALE");
        })).hasMessage("STALE");
        assertThatThrownBy(() -> service.apply(study, command, hash("a"), batch, ids -> java.util.Set.of(), () -> { }))
                .hasMessage("INACTIVE_ESTABLISHMENT");
        assertThatThrownBy(() -> service.apply(study, command, hash("a"),
                List.of(batch.getFirst(), price(randomUUID(), 2, "l", "1")), ids -> ids, () -> { }))
                .hasMessage("INCOMPATIBLE_UNIT");
        assertThat(service.current(study)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM prices.receipt WHERE study_id = ?", Integer.class, study))
                .isZero();
    }

    @Test
    void concurrentInsertsCannotExceedThousandPerStudyButCorrectionStillFits() throws Exception {
        var batch = IntStream.range(0, 999).mapToObj(i -> price(randomUUID(), 2, "g", "1")).toList();
        service.apply(study, command, hash("a"), batch, ids -> ids, () -> { });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(this::addLast);
            var two = pool.submit(this::addLast);
            assertThat(List.of(one.get(), two.get())).containsExactlyInAnyOrder("OK", "PRICE_LIMIT");
        }
        var correction = price(batch.getFirst().evidenceId(), 4, "g", "2");
        service.apply(study, randomUUID(), hash("c"), List.of(correction), ids -> ids, () -> { });
        assertThat(service.current(study)).hasSize(1000);
    }

    private String addLast() {
        try {
            service.apply(study, randomUUID(), hash("b"), List.of(price(randomUUID(), 2, "g", "1")), ids -> ids,
                    () -> { });
            return "OK";
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        }
    }

    private Price price(UUID id, long revision, String unit, String amount) {
        return new Price(id, revision, source, 1, 1, "Synthetic", LocalDate.of(2026, 12, 1),
                "CSV", shop, "Rice", "Grain", "Brown", "Bag", BigDecimal.ONE, unit, "USD",
                new BigDecimal(amount), null, false, "INCLUDED");
    }

    private static String hash(String digit) {
        return digit.repeat(64);
    }
}
