package ec.uio.surveys.domain;

import ec.uio.surveys.domain.Questionnaire.AnswerType;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.Question;
import ec.uio.surveys.domain.Questionnaire.Revision;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Answers refer to one-based positions in a published, immutable questionnaire. */
public final class SurveyResponses {
    private SurveyResponses() {}

    public enum Stop { CLOSED, REVOKED }

    public record Window(Instant opensAt, Instant closesAt, String noticeVersion) {
        public Window {
            if (opensAt == null || closesAt == null || !opensAt.isBefore(closesAt)
                    || noticeVersion == null || noticeVersion.isBlank()) {
                throw new IllegalArgumentException("INVALID_PUBLICATION");
            }
            noticeVersion = noticeVersion.strip();
        }

        public void requireActive(Instant now, Stop stop) {
            if (stop != null || now.isBefore(opensAt) || !now.isBefore(closesAt)) {
                throw new Questionnaire.PrivateResourceNotFound();
            }
        }
    }

    /** No study, owner, recruitment details or rationale cross the public boundary. */
    public record Prompt(String prompt, AnswerType type, List<String> options, boolean mandatory) {}
    public record Form(String title, long version, String noticeVersion, List<Prompt> prompts) {}
    public record Answer(int position, List<String> values) {
        public Answer {
            if (position < 1 || values == null || values.isEmpty()
                    || values.stream().anyMatch(v -> v == null || v.isBlank())) {
                throw new IllegalArgumentException("INVALID_ANSWER");
            }
            values = values.stream().map(String::strip).sorted().toList();
        }
    }

    public record Submission(UUID requestId, long version, String noticeVersion, boolean accepted, List<Answer> answers) {
        public Submission {
            if (requestId == null || version < 1 || !accepted || noticeVersion == null || noticeVersion.isBlank()) {
                throw new IllegalArgumentException("INVALID_SUBMISSION");
            }
            if (answers == null || answers.isEmpty() || answers.size() > 20 || answers.stream().anyMatch(java.util.Objects::isNull)) {
                throw new IllegalArgumentException("INVALID_ANSWERS");
            }
            answers = answers.stream().sorted(Comparator.comparingInt(Answer::position)).toList();
        }
    }

    public record Receipt(UUID id, Instant recordedAt) {}
    public record Count(String option, int votes, BigDecimal percent) {}
    public record Result(int position, int denominator, int missing, List<Count> options) {}
    public record Summary(long version, int received, int excluded, List<Result> questions) {}

    public static void requireApproved(Revision revision, long expected, Window window, Instant now) {
        if (revision.approval() == null || revision.version() != expected) {
            throw new IllegalStateException("APPROVED_REVISION_REQUIRED");
        }
        if (window == null || !now.isBefore(window.closesAt())) {
            throw new IllegalArgumentException("INVALID_PUBLICATION");
        }
    }

    public static Form form(Content content, long version, String notice) {
        return new Form(content.title(), version, notice, content.questions().stream()
                .map(q -> new Prompt(q.prompt(), q.type(), q.options(), q.mandatory())).toList());
    }

    public static void validate(Content content, long version, String notice, Submission submission) {
        if (submission == null || version != submission.version() || !notice.equals(submission.noticeVersion())) {
            throw new IllegalArgumentException("STALE_FORM_OR_NOTICE");
        }
        var answered = new HashSet<Integer>();
        var questions = content.questions();
        for (Answer answer : submission.answers()) {
            if (answer.position() > questions.size() || !answered.add(answer.position())) {
                throw new IllegalArgumentException("INVALID_QUESTION");
            }
            Question question = questions.get(answer.position() - 1);
            var values = answer.values();
            boolean valid = switch (question.type()) {
                case TEXT -> values.size() == 1;
                case SINGLE_CHOICE -> values.size() == 1 && question.options().contains(values.getFirst());
                case MULTIPLE_CHOICE -> values.size() <= question.options().size()
                        && values.stream().distinct().count() == values.size() && question.options().containsAll(values);
            };
            if (!valid) throw new IllegalArgumentException("INVALID_ANSWER");
        }
        for (int index = 0; index < questions.size(); index++) {
            if (questions.get(index).mandatory() && !answered.contains(index + 1)) {
                throw new IllegalArgumentException("MANDATORY_ANSWER_REQUIRED");
            }
        }
    }

    /** Percentages use respondents answering that question. Multiple-choice totals can exceed 100%. */
    public static Summary summarize(Content content, long version, String notice, List<Submission> responses) {
        int size = content.questions().size();
        int[] answered = new int[size];
        int[][] votes = new int[size][];
        for (int i = 0; i < size; i++) votes[i] = new int[content.questions().get(i).options().size()];
        int excluded = 0;
        for (Submission response : responses) {
            try {
                validate(content, version, notice, response);
            } catch (IllegalArgumentException invalid) {
                excluded++;
                continue;
            }
            for (Answer answer : response.answers()) {
                int i = answer.position() - 1;
                answered[i]++;
                var question = content.questions().get(i);
                if (question.type() == AnswerType.TEXT) continue;
                for (String value : answer.values()) votes[i][question.options().indexOf(value)]++;
            }
        }
        var questions = new ArrayList<Result>();
        for (int i = 0; i < size; i++) {
            var counts = new ArrayList<Count>();
            for (int j = 0; j < votes[i].length; j++) {
                BigDecimal percentage = answered[i] == 0 ? null : BigDecimal.valueOf(votes[i][j] * 100L)
                        .divide(BigDecimal.valueOf(answered[i]), 2, RoundingMode.HALF_UP);
                counts.add(new Count(content.questions().get(i).options().get(j), votes[i][j], percentage));
            }
            questions.add(new Result(i + 1, answered[i], responses.size() - excluded - answered[i], List.copyOf(counts)));
        }
        return new Summary(version, responses.size(), excluded, List.copyOf(questions));
    }
}
