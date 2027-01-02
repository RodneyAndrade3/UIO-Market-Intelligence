package ec.uio.studies.domain;

import java.time.Instant;
import java.util.UUID;

/** Immutable version-one Kafka fact; no transport or persistence dependencies. */
public record StudyCreated(UUID eventId, String eventType, int schemaVersion, String environment,
                           UUID aggregateId, long aggregateVersion, UUID correlationId,
                           Instant occurredAt, Payload payload) {
    public record Payload(DraftStudy study) {}

    public void validate(String expectedEnvironment) {
        if (eventId == null || !"StudyCreated".equals(eventType) || schemaVersion != 1
                || !expectedEnvironment.equals(environment) || aggregateId == null || aggregateVersion != 1
                || correlationId == null || occurredAt == null || payload == null || payload.study() == null) {
            throw new IllegalArgumentException("Invalid StudyCreated envelope");
        }
        var study = payload.study();
        if (!aggregateId.equals(study.id()) || study.ownerAccountId() == null || !"Draft".equals(study.state())
                || !occurredAt.equals(study.createdAt()) || !bounded(study.businessIdea(), 500)
                || !bounded(study.objective(), 2000) || !bounded(study.geographicReference(), 500)
                || study.geographicVersion() < 1 || !bounded(study.coverage(), 500)
                || !(study.synthetic() ? "SYNTHETIC_UNVERIFIED".equals(study.geographicStatus())
                        : StudyLocation.STATUS.equals(study.geographicStatus())
                        && StudyLocation.REFERENCE.equals(study.geographicReference()) && study.geographicVersion() == 1)
                || study.proposedAudience() == null || study.proposedAudience().length() > 1000
                || !("UNKNOWN".equals(study.audienceStatus()) || "PROPOSED".equals(study.audienceStatus()))) {
            throw new IllegalArgumentException("Invalid StudyCreated payload");
        }
    }
    private static boolean bounded(String value, int limit) {
        return value != null && !value.isEmpty() && value.length() <= limit;
    }
}
