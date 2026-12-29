package ec.uio.geography.adapters.out;

import static org.assertj.core.api.Assertions.assertThat;

import ec.uio.geography.domain.Geography.Decision;
import ec.uio.geography.domain.Geography.Establishment;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Scope;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Tag("publication")
class EstablishmentRevisionTest {
    private final UUID study = UUID.randomUUID();
    private final Point center = new Point(-0.22, -78.51);
    private final Scope scope = new Scope(study, UUID.randomUUID(), "Draft", null, center,
            500, "cafeteria", "Quito", true);

    @Test
    void latestRevisionAppliesBeforeActivityDecisionAndDistanceFilters() {
        int port = Integer.parseInt(System.getenv("GEO_TEST_DB_PORT"));
        var db = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + port + "/geography_db",
                "test_owner", System.getenv("GEO_TEST_DB_PASSWORD"));
        var tx = new DataSourceTransactionManager(db);
        var store = new JdbcGeographyStore(JdbcClient.create(db), tx, new JsonMapper());
        new TransactionTemplate(tx).executeWithoutResult(status -> {
            status.setRollbackOnly();
            var accepted = row(study, scope.activityCode(), center, Decision.ACCEPTED);
            var pending = row(study, scope.activityCode(), center, Decision.PENDING);
            var distant = row(study, scope.activityCode(), new Point(-0.24, -78.51), Decision.ACCEPTED);
            var foreign = row(UUID.randomUUID(), scope.activityCode(), center, Decision.ACCEPTED);
            var otherActivity = row(study, "bakery", center, Decision.ACCEPTED);
            var corrected = row(study, scope.activityCode(), null, Decision.CORRECTED);
            var rows = List.of(accepted, pending, distant, foreign, otherActivity, corrected);
            rows.forEach(store::insertCandidate);
            var ids = rows.stream().map(Establishment::id).toList();
            assertThat(store.activeEstablishments(scope, ids)).containsExactlyInAnyOrder(accepted.id(), corrected.id());
            store.appendEstablishment(new Establishment(accepted.id(), study, 2, accepted.name(), scope.activityCode(),
                    center, "MANUAL", "test", "Owner", Instant.EPOCH, Decision.REJECTED,
                    "Closed", scope.ownerId(), Instant.EPOCH));
            assertThat(store.activeEstablishments(scope, ids)).containsExactly(corrected.id());
            var latest = store.latest(study, scope.activityCode());
            assertThat(latest).containsExactlyInAnyOrder(pending, distant, corrected);
            assertThat(latest.getFirst()).isEqualTo(pending);
        });
    }

    private static Establishment row(UUID studyId, String category, Point point, Decision decision) {
        return new Establishment(UUID.randomUUID(), studyId, 1, "Test location", category, point,
                "MANUAL", "test", "Owner", Instant.EPOCH, decision, null, null, null);
    }
}
