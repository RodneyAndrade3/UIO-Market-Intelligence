package ec.uio.audit.application;

import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.Retention.Scope;
import ec.uio.audit.domain.Retention.Suppression;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Independent, append-only in-memory stand-in. Its lifetime must span backup restoration. */
public final class SuppressionJournal {
    public record Snapshot(UUID journalId, Environment environment, Map<UUID, Suppression> entries) {
        public Snapshot {
            entries = Map.copyOf(entries);
        }

        public long revision() { return entries.size(); }
    }

    private final UUID journalId;
    private final Environment environment;
    private final Map<UUID, Suppression> entries = new HashMap<>();
    private final Map<UUID, Long> epochs = new HashMap<>();

    public SuppressionJournal(Environment environment) {
        this(environment, UUID.randomUUID());
    }

    public SuppressionJournal(Environment environment, UUID journalId) {
        this.journalId = Objects.requireNonNull(journalId);
        this.environment = Objects.requireNonNull(environment);
    }

    synchronized void append(Suppression suppression) {
        Scope scope = suppression.scope();
        if (scope.environment() != environment) throw new IllegalArgumentException("Wrong environment");
        long latest = epochs.getOrDefault(scope.studyRef(), 0L);
        if (scope.controlEpoch() < latest) throw new IllegalStateException("Stale epoch");
        Suppression prior = entries.get(scope.requestId());
        if (suppression.equals(prior)) return;
        if (prior != null || scope.controlEpoch() == latest) throw new IllegalStateException("Conflicting suppression");
        entries.put(scope.requestId(), suppression);
        epochs.put(scope.studyRef(), scope.controlEpoch());
    }

    synchronized boolean current(Scope scope, Instant now) {
        Suppression entry = entries.get(scope.requestId());
        return entry != null && entry.scope().equals(scope) && now.isBefore(entry.expiry())
                && epochs.get(scope.studyRef()) == scope.controlEpoch();
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(journalId, environment, entries);
    }
}
