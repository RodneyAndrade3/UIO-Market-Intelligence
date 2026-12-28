package ec.uio.audit.application;

import ec.uio.audit.domain.Retention.Acknowledgement;
import ec.uio.audit.domain.Retention.Authorization;
import ec.uio.audit.domain.Retention.BackupExpiry;
import ec.uio.audit.domain.Retention.Owner;
import ec.uio.audit.domain.Retention.PurgeRequest;
import ec.uio.audit.domain.Retention.Scope;
import ec.uio.audit.domain.Retention.Suppression;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Models collection of evidence only. No data is deleted or restored. */
public final class RetentionCoordinator {
    public record Status(Set<Owner> pending, boolean backupsExpired, boolean overdue) {
        public boolean complete() { return pending.isEmpty() && backupsExpired; }
    }

    private static final class Plan {
        final PurgeRequest request;
        final Instant startedAt;
        final Instant backupsExpireAt;
        final Map<Owner, Acknowledgement> receipts = new EnumMap<>(Owner.class);
        BackupExpiry expiry;

        Plan(PurgeRequest request, Instant startedAt, Instant backupsExpireAt) {
            this.request = request;
            this.startedAt = startedAt;
            this.backupsExpireAt = backupsExpireAt;
        }
    }

    private final SuppressionJournal journal;
    private final Clock clock;
    private final Map<UUID, Plan> plans = new HashMap<>();

    public RetentionCoordinator(SuppressionJournal journal, Clock clock) {
        this.journal = Objects.requireNonNull(journal);
        this.clock = Objects.requireNonNull(clock);
    }

    public synchronized void plan(Authorization authority, Instant backupsExpireAt, Instant suppressionExpiry) {
        Instant now = clock.instant();
        PurgeRequest request = authority.request();
        if (!authority.restricted() || !authority.fenced() || authority.confirmedAt().isAfter(now)
                || !now.isBefore(authority.validUntil())) {
            throw new SecurityException("Current MS-02 restriction and fence required");
        }
        Plan prior = plans.get(request.scope().requestId());
        if (prior != null && (!prior.request.equals(request) || !prior.backupsExpireAt.equals(backupsExpireAt))) {
            throw new IllegalStateException("Conflicting plan");
        }
        if (!suppressionExpiry.isAfter(backupsExpireAt) || !suppressionExpiry.isAfter(request.deadline())
                || !now.isBefore(suppressionExpiry) || (prior == null && backupsExpireAt.isBefore(now))) {
            throw new IllegalArgumentException("Invalid coverage");
        }
        // Synchronous and independent of Kafka. Never expose a plan before recording its suppression.
        Instant recordedAt = prior == null ? now : prior.startedAt;
        journal.append(new Suppression(request.scope(), request.affected(), recordedAt, suppressionExpiry));
        if (prior == null) plans.put(request.scope().requestId(), new Plan(request, now, backupsExpireAt));
    }

    public synchronized void acknowledge(Acknowledgement receipt) {
        Plan plan = current(receipt.scope());
        if (!plan.request.affected().contains(receipt.owner()) || receipt.completedAt().isBefore(plan.startedAt)
                || receipt.completedAt().isAfter(clock.instant())) {
            throw new IllegalArgumentException("Invalid service receipt");
        }
        Acknowledgement prior = plan.receipts.putIfAbsent(receipt.owner(), receipt);
        if (prior != null && !prior.equals(receipt)) throw new IllegalStateException("Conflicting receipt");
    }

    public synchronized void confirmBackupExpiry(BackupExpiry evidence) {
        Plan plan = current(evidence.scope());
        if (evidence.verifiedAt().isBefore(plan.backupsExpireAt) || evidence.verifiedAt().isAfter(clock.instant())) {
            throw new IllegalArgumentException("Backup expiry not yet verified");
        }
        if (plan.expiry != null && !plan.expiry.equals(evidence)) throw new IllegalStateException("Conflicting expiry");
        plan.expiry = evidence;
    }

    public synchronized Status status(Scope scope) {
        Plan plan = current(scope);
        Set<Owner> pending = EnumSet.copyOf(plan.request.affected());
        pending.removeAll(plan.receipts.keySet());
        Instant deadline = plan.request.deadline();
        boolean overdue = (!pending.isEmpty() && !clock.instant().isBefore(deadline))
                || plan.receipts.values().stream().anyMatch(receipt -> receipt.completedAt().isAfter(deadline));
        return new Status(Set.copyOf(pending), plan.expiry != null, overdue);
    }

    private Plan current(Scope scope) {
        Plan plan = plans.get(scope.requestId());
        if (plan == null || !plan.request.scope().equals(scope) || !journal.current(scope, clock.instant())) {
            throw new IllegalStateException("Unknown, expired or superseded plan");
        }
        return plan;
    }
}
