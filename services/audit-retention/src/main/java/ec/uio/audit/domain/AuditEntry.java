package ec.uio.audit.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** A projection from a trusted producer. There is deliberately no extensible payload. */
public record AuditEntry(UUID eventId, UUID actorId, Action action, Resource resource,
                         Environment environment, Result result, Instant occurredAt, UUID correlationId) {
    public enum Action { CREATE, READ, UPDATE, EXPORT, RESTRICT, SUPPRESS, RESTORE, PROVIDER_CALL, MODEL_CALL }
    public enum Result { SUCCESS, DENIED, FAILED }
    public enum Kind { STUDY, EVIDENCE, SURVEY, REPORT, BACKUP }

    public record Resource(Kind kind, UUID id) {
        public Resource {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(id);
        }
    }

    public AuditEntry {
        Objects.requireNonNull(eventId);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(action);
        Objects.requireNonNull(resource);
        Objects.requireNonNull(environment);
        Objects.requireNonNull(result);
        Objects.requireNonNull(occurredAt);
        Objects.requireNonNull(correlationId);
    }
}
