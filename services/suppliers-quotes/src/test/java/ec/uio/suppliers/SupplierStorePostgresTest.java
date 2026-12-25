package ec.uio.suppliers;

import ec.uio.suppliers.adapters.out.JdbcSupplierStore;
import ec.uio.suppliers.application.SupplierService;
import ec.uio.suppliers.application.SupplierStore;
import ec.uio.suppliers.domain.Offer;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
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
class SupplierStorePostgresTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-06T12:00:00.123456789Z"), ZoneOffset.UTC);
    private static final String HASH = "a".repeat(64);
    private static SupplierStore store;
    private static SupplierService service;
    private final UUID study = randomUUID();
    private final UUID command = randomUUID();
    private final UUID source = randomUUID();
    private final UUID evidence = randomUUID();

    @BeforeAll
    static void migrate() {
        String url = System.getenv("SUPPLIERS_TEST_DB_URL");
        if (url == null || !url.endsWith("/suppliers_db")) {
            throw new IllegalStateException("Set SUPPLIERS_TEST_DB_URL to a disposable suppliers_db");
        }
        var db = new DriverManagerDataSource(url, System.getenv("SUPPLIERS_TEST_DB_USER"),
                System.getenv("SUPPLIERS_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(db).cleanDisabled(true).load().migrate();
        store = new JdbcSupplierStore(JdbcClient.create(db), new DataSourceTransactionManager(db),
                JsonMapper.builder().build());
        service = new SupplierService(store, CLOCK);
    }

    @Test
    void concurrentRetriesDecodeOnceAndRecheckAccessForEveryReceipt() throws Exception {
        var start = new CyclicBarrier(2);
        var decodes = new AtomicInteger();
        var checks = new AtomicInteger();
        var offer = offer(evidence, 1, "Mill");
        java.util.concurrent.Callable<SupplierStore.Receipt> send = () -> {
            start.await(10, TimeUnit.SECONDS);
            return service.apply(study, command, HASH, () -> {
                decodes.incrementAndGet();
                return List.of(offer);
            }, checks::incrementAndGet);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(send);
            var second = pool.submit(send);
            var receipt = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(receipt);
            assertThat(store.delivery(study, command).orElseThrow().receipt()).isEqualTo(receipt);
            assertThat(receipt.committedAt()).isEqualTo(CLOCK.instant());
        }
        assertThat(decodes.get()).isOne();
        assertThat(checks.get()).isEqualTo(2);
        assertThat(store.current(study)).hasSize(1);
        assertThatThrownBy(() -> service.apply(study, command, "b".repeat(64), List::of, () -> { }))
                .isInstanceOf(SupplierService.Conflict.class).hasMessage("IDEMPOTENCY_CONFLICT");
        assertThatThrownBy(() -> service.apply(study, command, HASH, List::of, () -> {
            throw new IllegalStateException("access revoked");
        })).hasMessage("access revoked");
    }

    @Test
    void rollsBackBothReceiptAndQuotesWhenAuthorizationChangesBeforeCommit() {
        var batch = List.of(offer(evidence, 1, "Mill"));
        assertThatThrownBy(() -> service.apply(study, command, HASH, () -> batch, () -> {
            throw new IllegalStateException("stale study");
        })).hasMessage("stale study");
        assertThat(store.current(study)).isEmpty();
        assertThat(store.delivery(study, command)).isEmpty();
        publish(command, batch);
        assertThat(store.current(study)).hasSize(1);
    }

    @Test
    void duplicateEvidenceRollsBackEarlierRowsOfTheBatch() {
        assertThatThrownBy(() -> publish(command, List.of(offer(evidence, 1, "Mill"), offer(evidence, 2, "Farm"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("INVALID_EVIDENCE_REVISION");
        assertThat(store.current(study)).isEmpty();
        assertThat(store.delivery(study, command)).isEmpty();
    }

    @Test
    void correctionMovesHistoryToCurrentBusinessAndRightsFilterBothReadPaths() {
        var original = offer(evidence, 1, "Mill");
        var corrected = offer(evidence, 2, "Farm");
        var oldId = publish(command, List.of(original)).suppliers().getFirst().supplierId();
        var newId = publish(randomUUID(), List.of(corrected)).suppliers().getFirst().supplierId();
        assertThat(newId).isNotEqualTo(oldId);
        assertThat(store.history(study, oldId)).isEmpty();
        assertThat(service.history(study, newId, Set::copyOf)).containsExactly(corrected, original);
        assertThat(service.history(study, newId, ids -> Set.of())).isEmpty();
        assertThat(service.list(study, "", 20, 0, ids -> Set.of()).total()).isZero();
        assertThat(service.list(study, "", 20, 0, Set::copyOf).suppliers()).singleElement()
                .satisfies(supplier -> assertThat(supplier.quotes()).containsExactly(corrected));
        assertThatThrownBy(() -> publish(randomUUID(), List.of(original)))
                .isInstanceOf(SupplierService.Conflict.class).hasMessage("EVIDENCE_REVISION_CONFLICT");
        assertThatThrownBy(() -> publish(randomUUID(), List.of(offer(evidence, 2, "Other"))))
                .isInstanceOf(SupplierService.Conflict.class);
        assertThat(store.history(study, newId)).hasSize(2);
    }

    @Test
    void normalizedBusinessesShareAnIdAndReceiptsStayScopedToTheStudy() {
        var batch = List.of(offer(evidence, 1, "Quito Mill"), offer(randomUUID(), 1, "  QUITO   mill "));
        var receipt = publish(command, batch);
        var id = receipt.suppliers().getFirst().supplierId();
        assertThat(receipt.suppliers()).hasSize(2).allMatch(row -> row.supplierId().equals(id));
        assertThat(service.list(study, "", 20, 0, Set::copyOf).total()).isOne();
        var other = randomUUID();
        assertThat(store.delivery(other, command)).isEmpty();
        assertThat(store.current(other)).isEmpty();
        assertThat(store.history(other, id)).isEmpty();
        var separate = service.apply(other, command, HASH, () -> batch, () -> { });
        assertThat(separate.receiptId()).isNotEqualTo(receipt.receiptId());
        assertThat(separate.suppliers().getFirst().supplierId()).isNotEqualTo(id);
        assertThat(store.history(study, id)).hasSize(2);
    }

    @Test
    void supplierLimitAppliesAcrossCommandsAndRejectsOnlyTheOverflow() {
        var batch = IntStream.range(0, 100).mapToObj(i -> offer(randomUUID(), 1, "Farm " + i)).toList();
        publish(command, batch);
        var overflow = randomUUID();
        assertThatThrownBy(() -> publish(overflow, List.of(offer(evidence, 1, "Another farm"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("SUPPLIER_LIMIT_EXCEEDED");
        assertThat(store.current(study)).hasSize(100);
        assertThat(store.delivery(study, overflow)).isEmpty();
    }

    private SupplierStore.Receipt publish(UUID key, List<Offer> batch) {
        return service.apply(study, key, HASH, () -> batch, () -> { });
    }

    private Offer offer(UUID id, long version, String name) {
        var today = LocalDate.now(CLOCK);
        return new Offer(id, version, source, 1, 1, "Owner", today, name, "Quito", "Beans", "Centro", null,
                "kg", BigDecimal.ONE, "USD", new BigDecimal("12.50"), null, today.plusDays(7), "Pickup", "Cash", null);
    }
}
