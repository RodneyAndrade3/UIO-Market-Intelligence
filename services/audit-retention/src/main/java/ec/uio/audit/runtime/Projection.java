package ec.uio.audit.runtime;

import com.google.protobuf.Message;
import ec.uio.audit.application.AuditProjection;
import ec.uio.audit.application.RetentionCoordinator;
import ec.uio.audit.application.SuppressionJournal;
import ec.uio.audit.domain.AuditEntry;
import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.Retention;
import ec.uio.audit.domain.Retention.Owner;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import ec.uio.contracts.audit.v1.Progress;
import ec.uio.contracts.audit.v1.RecordEntry;
import ec.uio.contracts.audit.v1.Restriction;
import ec.uio.contracts.audit.v1.Scope;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Replay only authenticated, verified facts at their original commit time. */
final class Projection {
    private static final Environment ENV = Environment.LOCAL;
    private final Journal.Stream stream;
    private Instant current;
    private final Clock replayClock = new Clock() {
        @Override public Instant instant() { return current; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    };
    private final Map<String, Fact> facts = new HashMap<>();
    private final Map<String, String> senders = new HashMap<>();
    private final Set<Message> commands = new HashSet<>();
    private final AuditProjection audit = new AuditProjection(ENV, replayClock);
    final SuppressionJournal journal;
    private final RetentionCoordinator coordinator;
    RecordEntry pending;

    Projection(UUID id, Journal.Stream stream) {
        this.stream = stream;
        journal = new SuppressionJournal(ENV, id);
        coordinator = new RetentionCoordinator(journal, replayClock);
    }

    void advance(Instant at) {
        if (current != null && at.isBefore(current)) throw new Journal.Unavailable();
        current = at;
    }

    void replay(RecordEntry event) {
        advance(time(event.getRecordedAt()));
        apply(event);
    }

    void record(RecordEntry event) {
        if (!time(event.getRecordedAt()).equals(current)) throw new IllegalArgumentException();
        if (apply(event)) pending = event;
    }

    private boolean apply(RecordEntry event) {
        if ((stream == Journal.Stream.AUDIT) != event.hasFact()) throw new IllegalArgumentException();
        String actor = event.getAuthenticatedProducer();
        return switch (event.getPayloadCase()) {
            case FACT -> {
                Fact fact = event.getFact();
                Owner.valueOf(actor);
                String prior = senders.putIfAbsent(fact.getEventId(), actor);
                if (prior != null && !prior.equals(actor)) throw new IllegalStateException("Wrong producer");
                audit.append(new AuditEntry(uuid(fact.getEventId()), uuid(fact.getActorId()),
                        AuditEntry.Action.valueOf(fact.getAction()), resource(fact.getResourceKind(), fact.getResourceId()),
                        Environment.valueOf(fact.getEnvironment()), AuditEntry.Result.valueOf(fact.getResult()),
                        time(fact.getOccurredAt()), uuid(fact.getCorrelationId())));
                yield facts.putIfAbsent(fact.getEventId(), fact) == null;
            }
            case PLAN -> {
                if (!actor.equals("MS_02")) throw new SecurityException();
                Restriction plan = event.getPlan();
                var owners = new HashSet<Owner>();
                for (String owner : plan.getOwnersList()) {
                    if (!owners.add(Owner.valueOf(owner))) throw new IllegalArgumentException();
                }
                var request = new Retention.PurgeRequest(scope(plan.getScope()), time(plan.getDeadline()), owners);
                window(plan.getConfirmedAt(), plan.getValidUntil());
                coordinator.plan(new Retention.Authorization(request, plan.getRestricted(), plan.getFenced(),
                        time(plan.getConfirmedAt()), time(plan.getValidUntil())), time(plan.getBackupsExpire()),
                        time(plan.getSuppressionExpires()));
                yield commands.add(plan.getScope());
            }
            case RECEIPT -> {
                var receipt = event.getReceipt();
                if (!receipt.getOwner().equals(actor)) throw new SecurityException();
                coordinator.acknowledge(new Retention.Acknowledgement(scope(receipt.getScope()),
                        Owner.valueOf(actor), time(receipt.getCompletedAt())));
                yield commands.add(receipt);
            }
            case EXPIRY -> {
                if (!actor.equals("BACKUP_CUSTODIAN")) throw new SecurityException();
                var expiry = event.getExpiry();
                coordinator.confirmBackupExpiry(new Retention.BackupExpiry(scope(expiry.getScope()),
                        time(expiry.getVerifiedAt())));
                yield commands.add(expiry);
            }
            default -> throw new IllegalArgumentException();
        };
    }

    Fact read(Grant grant) {
        window(grant.getValidFrom(), grant.getValidUntil());
        var reader = new AuditProjection.Reader(uuid(grant.getReaderId()), grant.getActive(), grant.getVerified(),
                grant.getAuditRead(), Environment.valueOf(grant.getEnvironment()),
                resource(grant.getResourceKind(), grant.getResourceId()),
                time(grant.getValidFrom()), time(grant.getValidUntil()));
        audit.read(reader, uuid(grant.getEventId()));
        return facts.get(grant.getEventId());
    }

    Progress status(Scope request) {
        var status = coordinator.status(scope(request));
        return Progress.newBuilder().setBackupsExpired(status.backupsExpired()).setOverdue(status.overdue())
                .setComplete(status.complete()).addAllPending(status.pending().stream().map(Enum::name).sorted().toList())
                .build();
    }

    private static AuditEntry.Resource resource(String kind, String id) {
        return new AuditEntry.Resource(AuditEntry.Kind.valueOf(kind), uuid(id));
    }

    static Retention.Scope scope(Scope scope) {
        return new Retention.Scope(Environment.valueOf(scope.getEnvironment()), uuid(scope.getRequestId()),
                uuid(scope.getStudyRef()), scope.getEpoch());
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException();
        return id;
    }

    private static Instant time(String value) {
        Instant at = Instant.parse(value);
        if (!at.toString().equals(value)) throw new IllegalArgumentException();
        return at;
    }

    private static void window(String from, String until) {
        if (time(until).isAfter(time(from).plusSeconds(60))) throw new SecurityException();
    }
}
