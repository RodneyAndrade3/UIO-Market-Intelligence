package ec.uio.surveys.domain;

import java.io.Serial;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** An owner reviews the exact version of a questionnaire and its recruitment plan together. */
public final class Questionnaire {
    public static final int MAX_RESPONSES = 500;

    /** These values come from authenticated MS-01 and authoritative MS-02 checks, never request fields. */
    public record Actor(UUID accountId, boolean active, boolean verified, boolean studyOwner) {}
    public record Study(UUID id, UUID ownerAccountId) {}

    public static final class PrivateResourceNotFound extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public PrivateResourceNotFound() { super("Resource not found"); }
    }

    public record RecruitmentPlan(String audience, String method, Integer responseTarget, String samplingRationale) {
        public RecruitmentPlan {
            audience = required(audience);
            method = required(method);
            if (responseTarget != null && (responseTarget < 1 || responseTarget > MAX_RESPONSES)) {
                throw new IllegalArgumentException("INVALID_TARGET");
            }
            if (responseTarget != null || samplingRationale != null) samplingRationale = required(samplingRationale);
        }
    }

    public enum AnswerType { TEXT, SINGLE_CHOICE, MULTIPLE_CHOICE }

    public record Question(String prompt, String purpose, String rationale, AnswerType type,
                           List<String> options, boolean mandatory) {
        public Question {
            prompt = required(prompt);
            purpose = required(purpose);
            rationale = required(rationale);
            if (type == null || options == null) throw new IllegalArgumentException("INVALID_ANSWER_TYPE");
            options = options.stream().map(Questionnaire::required).toList();
            boolean validOptions = type == AnswerType.TEXT ? options.isEmpty()
                    : options.size() >= 2 && options.stream().distinct().count() == options.size();
            if (!validOptions) {
                throw new IllegalArgumentException("INVALID_OPTIONS");
            }
        }
    }

    /** A draft can be saved before the recruitment plan or questions are complete. */
    public record Content(String title, List<Question> questions, RecruitmentPlan recruitment) {
        public Content {
            title = required(title);
            if (questions == null || questions.size() > 20 || questions.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("INVALID_QUESTIONS");
            }
            questions = List.copyOf(questions);
        }
    }

    public record Approval(UUID accountId, Instant approvedAt) {}
    public record Revision(UUID id, UUID studyId, long version, Content content, Approval approval) {}

    private final Revision revision;

    private Questionnaire(Revision revision) {
        this.revision = revision;
    }

    /** Accept only persisted state supplied by the storage adapter. */
    public static Questionnaire restore(Revision stored) {
        if (stored.id() == null || stored.studyId() == null || stored.version() < 1 || stored.content() == null) {
            throw new IllegalArgumentException("INVALID_REVISION");
        }
        return new Questionnaire(stored);
    }

    public static Questionnaire draft(Actor actor, Study study, UUID generatedId, Content content) {
        requireOwner(actor, study);
        return new Questionnaire(new Revision(Objects.requireNonNull(generatedId), study.id(), 1,
                Objects.requireNonNull(content), null));
    }

    public Revision read(Actor actor, Study study) {
        requireOwner(actor, study);
        if (!revision.studyId().equals(study.id())) throw new PrivateResourceNotFound();
        return revision;
    }

    public Questionnaire edit(Actor actor, Study study, long expectedVersion, Content content) {
        requireDraft(actor, study, expectedVersion);
        return new Questionnaire(new Revision(revision.id(), revision.studyId(), Math.incrementExact(expectedVersion),
                Objects.requireNonNull(content), null));
    }

    public Questionnaire approve(Actor actor, Study study, long expectedVersion, boolean audienceConfirmed, Instant now) {
        requireDraft(actor, study, expectedVersion);
        if (!audienceConfirmed) throw new IllegalStateException("AUDIENCE_NOT_CONFIRMED");
        if (revision.content().questions().isEmpty() || revision.content().recruitment() == null) {
            throw new IllegalStateException("INCOMPLETE_QUESTIONNAIRE");
        }
        return new Questionnaire(new Revision(revision.id(), revision.studyId(), expectedVersion, revision.content(),
                new Approval(actor.accountId(), Objects.requireNonNull(now))));
    }

    private void requireDraft(Actor actor, Study study, long expectedVersion) {
        read(actor, study);
        if (revision.version() != expectedVersion) throw new IllegalStateException("STALE_QUESTIONNAIRE");
        if (revision.approval() != null) throw new IllegalStateException("ALREADY_APPROVED");
    }

    public static void requireOwner(Actor actor, Study study) {
        if (actor == null || study == null || actor.accountId() == null || study.id() == null
                || !actor.active() || !actor.verified() || !actor.studyOwner()
                || !actor.accountId().equals(study.ownerAccountId())) {
            throw new PrivateResourceNotFound();
        }
    }

    private static String required(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("INVALID_QUESTIONNAIRE_TEXT");
        return text.strip();
    }
}
