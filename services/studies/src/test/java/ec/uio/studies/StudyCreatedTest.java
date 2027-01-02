package ec.uio.studies;

import ec.uio.studies.domain.DraftStudy;
import ec.uio.studies.domain.StudyCreated;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudyCreatedTest {
    @Test void ownerSelectedEventsRequireTheCorrectReferenceVersionAndStatus() {
        var id = UUID.randomUUID();
        var created = Instant.parse("2026-01-01T12:00:00Z");
        for (var reference : java.util.List.of("owner:quito", "other")) {
            for (var status : java.util.List.of("OWNER_SELECTED", "SYNTHETIC_UNVERIFIED")) {
                for (int version : new int[]{1, 2}) {
                    var draft = new DraftStudy(id, UUID.randomUUID(), "Draft", "Cafe", "Compare",
                            reference, version, "Quito", status, false, "", "UNKNOWN", created);
                    var event = new StudyCreated(UUID.randomUUID(), "StudyCreated", 1, "test", id, 1,
                            UUID.randomUUID(), created, new StudyCreated.Payload(draft));
                    if (reference.equals("owner:quito") && status.equals("OWNER_SELECTED") && version == 1) {
                        event.validate("test");
                    } else {
                        assertThatThrownBy(() -> event.validate("test")).isInstanceOf(IllegalArgumentException.class);
                    }
                }
            }
        }
    }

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
