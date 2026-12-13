package ec.uio.studies;

import ec.uio.studies.domain.DraftStudy;
import ec.uio.studies.domain.StudyCreated;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudyCreatedTest {
    @Test void versionEnvironmentAndStudyIdentityMustMatchBeforeProjection() {
        UUID id = UUID.randomUUID();
        var now = Instant.parse("2020-01-01T00:00:00Z");
        var study = new DraftStudy(id, UUID.randomUUID(), "Draft", "Synthetic idea", "Synthetic objective",
                "synthetic:quito-pilot", 1, "500m circle", "SYNTHETIC_UNVERIFIED", true, "", "UNKNOWN", now);
        var payload = new StudyCreated.Payload(study);
        new StudyCreated(UUID.randomUUID(), "StudyCreated", 1, "test", id, 1, UUID.randomUUID(), now, payload).validate("test");
        assertThatThrownBy(() -> new StudyCreated(UUID.randomUUID(), "StudyCreated", 2, "test", id, 1,
                UUID.randomUUID(), now, payload).validate("test")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StudyCreated(UUID.randomUUID(), "StudyCreated", 1, "foreign", id, 1,
                UUID.randomUUID(), now, payload).validate("test")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StudyCreated(UUID.randomUUID(), "StudyCreated", 1, "test", UUID.randomUUID(), 1,
                UUID.randomUUID(), now, payload).validate("test")).isInstanceOf(IllegalArgumentException.class);
    }
}
