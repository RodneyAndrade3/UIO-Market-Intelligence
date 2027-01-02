package ec.uio.studies;

import ec.uio.studies.adapters.out.SyntheticScopeCatalog;
import ec.uio.studies.domain.StudyCommand;
import ec.uio.studies.domain.StudyLocation;
import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.adapters.out.JdbcStudyStore;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudyRulesTest {
    @Test void ownerCoordinatesStayInThePrivateRowAndOutOfTheEvent() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var transaction = new TransactionTemplate(mock(PlatformTransactionManager.class));
        var store = new JdbcStudyStore(jdbc, transaction, "test");
        var area = new StudyLocation(-0.213456, -78.512345, 750);
        var request = new StudyCommand(UUID.randomUUID(), "owner-area", "Cafe", "Compare",
                StudyLocation.REFERENCE, 1, "", UUID.randomUUID(), area);
        var result = new CreateStudy(new SyntheticScopeCatalog(), store).create(request);
        assertThat(result.study().synthetic()).isFalse();
        var insert = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO studies.study("), insert.capture());
        assertThat(insert.getValue()).endsWith(area.latitude(), area.longitude(), area.radiusM());
        var event = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO studies.outbox("), event.capture());
        String payload = (String) event.getValue()[5];
        assertThat(payload).contains("owner:quito", "OWNER_SELECTED")
                .doesNotContain("-0.213456", "-78.512345", "latitude", "longitude");
    }

    @Test void ownerStudyIsBoundToItsVersionedQuitoArea() throws Exception {
        var catalog = new SyntheticScopeCatalog();
        var point = new StudyLocation(-0.2, -78.5, 750);
        var area = catalog.resolve("owner:quito", 1, point);
        assertThat(area.synthetic()).isFalse();
        assertThat(area.centerLatitude()).isEqualTo(point.latitude());
        assertThat(area.centerLongitude()).isEqualTo(point.longitude());
        assertThat(area.maxRadiusM()).isEqualTo(750);
        assertThat(area.status()).isEqualTo("OWNER_SELECTED");
        assertThatThrownBy(() -> catalog.resolve("synthetic:quito-pilot", 1, point)).hasMessage("INVALID_STUDY_LOCATION");
        assertThatThrownBy(() -> catalog.resolve("owner:quito", 2, point)).hasMessage("INVALID_STUDY_LOCATION");
        assertThatThrownBy(() -> catalog.resolve("owner:quito", 1, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectInvalidCoordinatesAndRadiusAtTheDomainBoundary() {
        for (double[] input : new double[][] {
                {Double.NaN, -78.5, 500}, {-0.51, -78.5, 500}, {0.11, -78.5, 500},
                {-0.2, Double.POSITIVE_INFINITY, 500}, {-0.2, -78.71, 500}, {-0.2, -78.29, 500},
                {-0.2, -78.5, 99}, {-0.2, -78.5, 3001}}) {
            assertThatThrownBy(() -> new StudyLocation(input[0], input[1], (int) input[2]))
                    .hasMessage("INVALID_STUDY_LOCATION");
        }
    }

    @Test void fixtureIsExplicitlySyntheticAndOnlyOneVersionedQuitoScopeExists() throws Exception {
        var catalog = new SyntheticScopeCatalog();
        var scope = catalog.resolve("synthetic:quito-pilot", 1);
        assertThat(scope.synthetic()).isTrue();
        assertThat(scope.status()).isEqualTo("SYNTHETIC_UNVERIFIED");
        assertThat(scope.coverage()).contains("Quito", "500 m");
        assertThat(scope.maxRadiusM()).isEqualTo(500);
        assertThat(scope.centerLatitude()).isEqualTo(-0.2202);
        assertThat(scope.centerLongitude()).isEqualTo(-78.5123);
        assertThat(scope.activityCode()).isEqualTo("cafeteria");
        assertThatThrownBy(() -> catalog.resolve("Guayaquil", 1)).hasMessage("UNKNOWN_GEOGRAPHIC_REFERENCE");
        assertThatThrownBy(() -> catalog.resolve("synthetic:quito-pilot", 2)).hasMessage("UNSUPPORTED_GEOGRAPHIC_VERSION");
    }
    @Test void rejectsIncompleteInputAndUnboundedKeys() {
        UUID owner = UUID.randomUUID();
        assertThatThrownBy(() -> new StudyCommand(owner, "k", " ", "o", "ref", 1, "", UUID.randomUUID()))
                .hasMessage("INVALID_BUSINESS_IDEA");
        assertThatThrownBy(() -> new StudyCommand(owner, "k", "i", "", "ref", 1, "", UUID.randomUUID()))
                .hasMessage("INVALID_OBJECTIVE");
        assertThatThrownBy(() -> new StudyCommand(owner, "k", "i", "o", "ref", 0, "", UUID.randomUUID()))
                .hasMessage("INCOMPLETE_GEOGRAPHIC_REFERENCE");
        assertThatThrownBy(() -> new StudyCommand(owner, "x".repeat(129), "i", "o", "ref", 1, "", UUID.randomUUID()))
                .hasMessage("INVALID_IDEMPOTENCY_KEY");
    }
}
