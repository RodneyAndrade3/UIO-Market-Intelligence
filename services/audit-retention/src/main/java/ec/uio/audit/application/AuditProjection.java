package ec.uio.audit.application;

import ec.uio.audit.domain.AuditEntry;
import ec.uio.audit.domain.AuditEntry.Resource;
import ec.uio.audit.domain.Environment;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public final class AuditProjection {
    /** Trusted, freshly resolved permissions for this reader and this resource only. */
    public record Reader(UUID accountId, boolean active, boolean verified, boolean auditRead,
                         Environment environment, Resource resource, Instant validFrom, Instant validUntil) {}

    private final Environment environment;
    private final Clock clock;
    private final Map<UUID, AuditEntry> entries = new HashMap<>();

    public AuditProjection(Environment environment, Clock clock) {
        this.environment = Objects.requireNonNull(environment);
        this.clock = Objects.requireNonNull(clock);
    }

    public synchronized void append(AuditEntry entry) {
        if (entry.environment() != environment || entry.occurredAt().isAfter(clock.instant())) {
            throw new IllegalArgumentException("Invalid audit scope or time");
        }
        AuditEntry prior = entries.putIfAbsent(entry.eventId(), entry);
        if (prior != null && !prior.equals(entry)) throw new IllegalStateException("Event ID reused");
    }

    public synchronized AuditEntry read(Reader reader, UUID eventId) {
        AuditEntry entry = entries.get(eventId);
        Instant now = clock.instant();
        if (reader == null || reader.accountId() == null || !reader.active() || !reader.verified()
                || !reader.auditRead() || reader.environment() != environment
                || reader.validFrom() == null || now.isBefore(reader.validFrom())
                || reader.validUntil() == null || !now.isBefore(reader.validUntil())
                || entry == null || !entry.resource().equals(reader.resource())) {
            throw new SecurityException("Resource not found");
        }
        return entry;
    }
}
