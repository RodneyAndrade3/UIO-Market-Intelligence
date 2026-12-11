package ec.uio.studies;

import ec.uio.studies.adapters.out.SyntheticScopeCatalog;
import ec.uio.studies.domain.StudyCommand;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudyRulesTest {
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
