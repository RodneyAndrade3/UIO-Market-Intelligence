package ec.uio.audit.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Trusted facts, kept separate from any broker or storage representation. */
public final class Retention {
    private Retention() {}

    public enum Owner { MS_01, MS_02, MS_03, MS_04, MS_05, MS_06, MS_07, MS_08, MS_09, MS_10 }

    public record Scope(Environment environment, UUID requestId, UUID studyRef, long controlEpoch) {
        public Scope {
            Objects.requireNonNull(environment);
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(studyRef);
            if (controlEpoch < 1) throw new IllegalArgumentException("Invalid control epoch");
        }
    }

    public record PurgeRequest(Scope scope, Instant deadline, Set<Owner> affected) {
        public PurgeRequest {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(deadline);
            affected = Set.copyOf(affected);
            if (affected.isEmpty()) throw new IllegalArgumentException("Missing affected services");
        }
    }

    /** MS-02 confirms restriction and write fencing for this exact command. */
    public record Authorization(PurgeRequest request, boolean restricted, boolean fenced,
                                Instant confirmedAt, Instant validUntil) {
        public Authorization {
            Objects.requireNonNull(request);
            Objects.requireNonNull(confirmedAt);
            Objects.requireNonNull(validUntil);
        }
    }

    public record Suppression(Scope scope, Set<Owner> affected, Instant recordedAt, Instant expiry) {
        public Suppression {
            Objects.requireNonNull(scope);
            affected = Set.copyOf(affected);
            if (affected.isEmpty()) throw new IllegalArgumentException("Missing affected services");
            Objects.requireNonNull(recordedAt);
            Objects.requireNonNull(expiry);
            if (!expiry.isAfter(recordedAt)) throw new IllegalArgumentException("Invalid suppression expiry");
        }
    }

    public record Acknowledgement(Scope scope, Owner owner, Instant completedAt) {
        public Acknowledgement {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(completedAt);
        }
    }

    public record BackupExpiry(Scope scope, Instant verifiedAt) {
        public BackupExpiry {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(verifiedAt);
        }
    }
}
