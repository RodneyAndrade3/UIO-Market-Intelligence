package ec.uio.evidence.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.HashSet;
import java.util.Objects;
import java.util.UUID;

import static ec.uio.evidence.domain.EvidenceProblem.invalid;
import static ec.uio.evidence.domain.EvidenceValue.required;

public final class Records {
    private Records() {
    }

    public enum Method { MANUAL, CSV }
    public enum Use { STORAGE, DISPLAY, REDISTRIBUTION, MODEL }
    public enum Review { PENDING, VERIFIED, DISCARDED }
    public enum Decision { VERIFY, CORRECT, DISCARD }
    public enum ImportState { PREPARED, INVALID, CONFIRMED }
    public enum PublicationState { PENDING, CONFIRMED, REJECTED }

    public record Rights(boolean storage, boolean display, boolean redistribution, boolean modelUse,
                         String approvalReference, Instant validUntil, boolean revoked) {
        public Rights {
            approvalReference = required(approvalReference, "approvalReference");
        }

        public boolean allows(Use use, Instant now) {
            return !revoked && (validUntil == null || now.isBefore(validUntil)) && switch (use) {
                case STORAGE -> storage;
                case DISPLAY -> display;
                case REDISTRIBUTION -> redistribution;
                case MODEL -> modelUse;
            };
        }
    }

    public record SourceDetails(String reference, Method method, String coverage, String license, String attribution,
                                LocalDate observedOn, LocalDate acquiredOn) {
        public SourceDetails {
            reference = required(reference, "reference");
            coverage = required(coverage, "coverage");
            license = required(license, "license");
            attribution = required(attribution, "attribution");
            if (method == null || observedOn == null || acquiredOn == null || acquiredOn.isBefore(observedOn)) {
                throw invalid("Method and observation/acquisition dates in chronological order are required");
            }
        }
    }

    public record Source(UUID id, UUID studyId, int version, SourceDetails details, Rights rights, UUID actor,
                         Instant recordedAt) {
        public Source withRights(Rights replacement, UUID by, Instant now) {
            return new Source(id, studyId, version + 1, details, replacement, by, now);
        }
    }

    public record Evidence(UUID id, UUID studyId, UUID sourceId, int sourceVersion, UUID batchId, int version,
                           Review review, EvidenceValue value, LocalDate observedOn, UUID actor, Instant recordedAt,
                           String reason) {
        public Evidence decide(Decision decision, EvidenceValue correction, String cause, UUID by, Instant now) {
            if (review == Review.DISCARDED || (decision == Decision.VERIFY && review == Review.VERIFIED)) {
                throw EvidenceProblem.conflict("Review transition is not available");
            }
            if (decision == Decision.CORRECT) {
                if (correction == null || correction.type() != value.type()) {
                    throw invalid("Correction must be the same evidence type");
                }
                validateDate(correction, observedOn);
            } else if (correction != null) {
                throw invalid("Correction is accepted only with CORRECT");
            }
            Review revised = switch (decision) {
                case VERIFY -> Review.VERIFIED;
                case CORRECT -> Review.PENDING;
                case DISCARD -> Review.DISCARDED;
            };
            return new Evidence(id, studyId, sourceId, sourceVersion, batchId, version + 1, revised,
                    correction == null ? value : correction, observedOn, by, now, required(cause, "reason"));
        }

        public boolean isStale(LocalDate today) {
            return switch (value.type()) {
                case ESTABLISHMENT -> false;
                case PRICE -> !today.isBefore(observedOn.plusDays(30));
                case SUPPLIER -> !today.isBefore(observedOn.plusDays(90));
            };
        }
    }

    public static void validateDate(EvidenceValue value, LocalDate observedOn) {
        var quote = value.supplier();
        if (quote != null && quote.validThrough() != null && quote.validThrough().isBefore(observedOn)) {
            throw invalid("Quote validity precedes its observation date");
        }
    }

    public record ImportRow(int line, EvidenceValue value, String error) {
        public ImportRow withError(String message) {
            return new ImportRow(line, null, message);
        }
    }

    public record Batch(UUID id, UUID studyId, UUID sourceId, int sourceVersion, EvidenceValue.Type type,
                        ImportState state, List<ImportRow> rows, List<UUID> evidenceIds, UUID actor,
                        Instant preparedAt, UUID confirmedBy, Instant confirmedAt) {
        public Batch {
            rows = List.copyOf(rows);
            evidenceIds = List.copyOf(evidenceIds);
        }

        public Batch confirm(List<UUID> ids, UUID by, Instant now) {
            return new Batch(id, studyId, sourceId, sourceVersion, type, ImportState.CONFIRMED, rows, ids, actor,
                    preparedAt, by, now);
        }
    }

    public record Fence(long studyVersion, long controlEpoch, String scopeRef, long scopeVersion) { }

    public record PublicationRow(Evidence evidence, Source source, int policyVersion) { }

    public record PublicationRejection(String code, Instant recordedAt) {
        public PublicationRejection {
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}") || recordedAt == null) {
                throw invalid("Invalid publication rejection");
            }
        }
    }

    public record Publication(UUID commandId, UUID studyId, UUID targetId, EvidenceValue.Type type, Fence fence,
                              UUID actor, Instant requestedAt, List<PublicationRow> rows, Receipt receipt,
                              PublicationRejection rejection) {
        public Publication {
            rows = List.copyOf(rows);
            if (receipt != null && rejection != null) {
                throw EvidenceProblem.conflict("Publication cannot be confirmed and rejected");
            }
        }

        public PublicationState state() {
            if (rejection != null) {
                return PublicationState.REJECTED;
            }
            return receipt == null ? PublicationState.PENDING : PublicationState.CONFIRMED;
        }

        public boolean matches(Receipt confirmation) {
            return confirmation != null && commandId.equals(confirmation.commandId())
                    && studyId.equals(confirmation.studyId()) && type == confirmation.type()
                    && confirmation.receiptId() != null && confirmation.appliedAt() != null
                    && confirmation.appliedCount() == rows.size() && matchesItems(confirmation);
        }

        public Publication confirm(Receipt confirmation) {
            if (rejection != null || !matches(confirmation)) {
                throw EvidenceProblem.conflict("Destination receipt does not match the publication");
            }
            if (receipt != null) {
                if (!Objects.equals(receipt, confirmation)) {
                    throw EvidenceProblem.conflict("Destination returned a different receipt for the same command");
                }
                return this;
            }
            return new Publication(commandId, studyId, targetId, type, fence, actor, requestedAt, rows, confirmation, null);
        }

        public Publication reject(PublicationRejection outcome) {
            if (receipt != null || (rejection != null && !rejection.equals(outcome))) {
                throw EvidenceProblem.conflict("Publication already has a different final outcome");
            }
            return new Publication(commandId, studyId, targetId, type, fence, actor, requestedAt, rows, null, outcome);
        }

        private boolean matchesItems(Receipt confirmation) {
            var outstanding = new HashSet<EvidenceVersion>();
            for (PublicationRow row : rows) {
                outstanding.add(new EvidenceVersion(row.evidence().id(), row.evidence().version()));
            }
            for (AppliedItem item : confirmation.items()) {
                if (item.ownerRecordId() == null || !outstanding.remove(new EvidenceVersion(item.evidenceId(),
                        item.evidenceVersion()))) {
                    return false;
                }
            }
            return outstanding.isEmpty();
        }
    }

    private record EvidenceVersion(UUID id, long version) { }

    public record AppliedItem(UUID evidenceId, long evidenceVersion, UUID ownerRecordId) { }

    public record Receipt(UUID commandId, UUID studyId, EvidenceValue.Type type, UUID receiptId, Instant appliedAt,
                          int appliedCount, List<AppliedItem> items) {
        public Receipt {
            items = List.copyOf(items);
        }
    }
}
