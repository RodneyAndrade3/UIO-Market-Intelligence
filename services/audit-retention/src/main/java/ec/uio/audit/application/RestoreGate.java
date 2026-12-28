package ec.uio.audit.application;

import ec.uio.audit.application.SuppressionJournal.Snapshot;
import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.Retention.Owner;
import ec.uio.audit.domain.Retention.Scope;
import ec.uio.audit.domain.Retention.Suppression;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One isolated restore attempt. Decisions are point-in-time and cannot be cached. */
public final class RestoreGate {
    public record Backup(UUID backupId, Environment environment, Instant expiresAt) {
        public Backup {
            Objects.requireNonNull(backupId);
            Objects.requireNonNull(environment);
            Objects.requireNonNull(expiresAt);
        }
    }

    /** A trusted verifier compares the independent checkpoint and verifies the restored backup. */
    public record Verification(UUID restoreId, UUID backupId, Snapshot checkpoint,
                               boolean permissionsVerified, boolean integrityVerified,
                               Instant verifiedAt, Instant validUntil) {}

    public record Reapplication(UUID restoreId, Scope scope, Owner owner, Instant completedAt) {
        public Reapplication {
            Objects.requireNonNull(restoreId);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(completedAt);
        }
    }

    private record Target(Scope scope, Owner owner) {}

    private final UUID restoreId = UUID.randomUUID();
    private final Backup backup;
    private final SuppressionJournal journal;
    private final Clock clock;
    private final Instant startedAt;
    private final Map<Target, Reapplication> receipts = new HashMap<>();

    private RestoreGate(Backup backup, SuppressionJournal journal, Clock clock) {
        this.backup = Objects.requireNonNull(backup);
        this.journal = Objects.requireNonNull(journal);
        this.clock = Objects.requireNonNull(clock);
        startedAt = clock.instant();
    }

    public static RestoreGate begin(Backup backup, SuppressionJournal journal, Clock clock) {
        return new RestoreGate(backup, journal, clock);
    }

    public UUID restoreId() { return restoreId; }

    public synchronized void reapply(Reapplication receipt) {
        Snapshot current = journal.snapshot();
        Suppression entry = current.entries().get(receipt.scope().requestId());
        Instant now = clock.instant();
        if (!restoreId.equals(receipt.restoreId()) || backup.environment() != current.environment()
                || entry == null || !entry.scope().equals(receipt.scope())
                || !entry.affected().contains(receipt.owner()) || !now.isBefore(entry.expiry())
                || receipt.completedAt().isBefore(entry.recordedAt())
                || !now.isBefore(backup.expiresAt()) || receipt.completedAt().isBefore(startedAt)
                || receipt.completedAt().isAfter(now)) {
            throw new IllegalArgumentException("Invalid replay receipt");
        }
        Target target = new Target(receipt.scope(), receipt.owner());
        Reapplication prior = receipts.putIfAbsent(target, receipt);
        if (prior != null && !prior.equals(receipt)) throw new IllegalStateException("Conflicting replay receipt");
    }

    public synchronized boolean canResume(Verification proof) {
        Snapshot current = journal.snapshot();
        Instant now = clock.instant();
        if (proof == null || !restoreId.equals(proof.restoreId()) || !backup.backupId().equals(proof.backupId())
                || !proof.permissionsVerified() || !proof.integrityVerified()
                || proof.verifiedAt() == null || proof.verifiedAt().isBefore(startedAt) || proof.verifiedAt().isAfter(now)
                || proof.validUntil() == null || !now.isBefore(proof.validUntil()) || !now.isBefore(backup.expiresAt())
                || current.environment() != backup.environment() || !current.equals(proof.checkpoint())) {
            return false;
        }
        for (Suppression entry : current.entries().values()) {
            if (!now.isBefore(entry.expiry())) return false;
            for (Owner owner : entry.affected()) {
                Reapplication receipt = receipts.get(new Target(entry.scope(), owner));
                if (receipt == null || receipt.completedAt().isAfter(proof.verifiedAt())) return false;
            }
        }
        return true;
    }
}
