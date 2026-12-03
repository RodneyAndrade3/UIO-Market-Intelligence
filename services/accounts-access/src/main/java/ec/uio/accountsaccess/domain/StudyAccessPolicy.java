package ec.uio.accountsaccess.domain;

import java.io.Serial;
import java.util.Objects;
import java.util.UUID;

/** Version 1 authorization contract; no study storage or transport is implemented here. */
public final class StudyAccessPolicy {
    public enum Operation {
        GEOGRAPHIC_QUERY, EVIDENCE_ENTRY, EVIDENCE_IMPORT, GAP_ASSESSMENT, SURVEY_DRAFT, REPORT
    }
    public record StudyScope(UUID studyId, UUID ownerAccountId) {
        public StudyScope { Objects.requireNonNull(studyId); Objects.requireNonNull(ownerAccountId); }
    }
    public record ResourceScope(UUID resourceId, UUID studyId) {
        public ResourceScope { Objects.requireNonNull(resourceId); Objects.requireNonNull(studyId); }
    }
    public static final class PrivateResourceNotFound extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public PrivateResourceNotFound() { super("Resource not found"); }
    }

    public void requireOwner(Account actor, StudyScope study, Operation operation) {
        Objects.requireNonNull(operation);
        if (actor == null || study == null || !actor.canSignIn()
                || !actor.roles().contains(Account.Role.STUDY_OWNER)
                || !actor.id().equals(study.ownerAccountId())) {
            throw new PrivateResourceNotFound();
        }
    }

    public void requireResource(Account actor, StudyScope study, ResourceScope resource, Operation operation) {
        requireOwner(actor, study, operation);
        if (resource == null || !study.studyId().equals(resource.studyId())) {
            throw new PrivateResourceNotFound();
        }
    }
}
