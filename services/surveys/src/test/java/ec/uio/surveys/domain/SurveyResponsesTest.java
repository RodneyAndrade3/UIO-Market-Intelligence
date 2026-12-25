package ec.uio.surveys.domain;

import ec.uio.surveys.domain.Questionnaire.AnswerType;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Question;
import ec.uio.surveys.domain.SurveyResponses.Answer;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Window;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SurveyResponsesTest {
    private static final Content CONTENT = new Content("Survey", List.of(
            new Question("When?", "Purpose", "Why", AnswerType.SINGLE_CHOICE, List.of("AM", "PM"), true),
            new Question("Options?", "Purpose", "Why", AnswerType.MULTIPLE_CHOICE, List.of("Coffee", "Tea"), false),
            new Question("Other?", "Purpose", "Why", AnswerType.TEXT, List.of(), false)), null);

    @Test
    void opensInclusivelyAndClosesExclusively() {
        var start = Instant.parse("2026-01-01T00:00:00Z");
        var end = start.plusSeconds(60);
        var window = new Window(start, end, "v1");
        window.requireActive(start, null);
        assertThrows(PrivateResourceNotFound.class, () -> window.requireActive(start.minusNanos(1), null));
        assertThrows(PrivateResourceNotFound.class, () -> window.requireActive(end, null));
        for (Stop reason : Stop.values()) {
            assertThrows(PrivateResourceNotFound.class, () -> window.requireActive(start, reason));
        }
        assertThrows(IllegalArgumentException.class, () -> new Window(start, start, "v1"));
        assertThrows(IllegalArgumentException.class, () -> new Window(start, end, " "));
    }

    @Test
    void consentAndExactVersionAreMandatory() {
        var answers = List.of(answer(1, "AM"));
        assertThrows(IllegalArgumentException.class, () -> new Submission(UUID.randomUUID(), 1, "v1", false, answers));
        assertThrows(IllegalArgumentException.class, () -> SurveyResponses.validate(CONTENT, 2, "v1", entry(answers)));
        assertThrows(IllegalArgumentException.class, () -> SurveyResponses.validate(CONTENT, 1, "v2", entry(answers)));
    }

    @Test
    void missingUnknownAndDuplicateAnswersAreRejected() {
        Answer am = answer(1, "AM");
        for (var items : List.of(List.of(answer(2, "Tea")), List.of(am, am), List.of(am, answer(4, "Other")),
                List.of(answer(1, "X")), List.of(answer(1, "AM", "PM")), List.of(am, answer(2, "Tea", "Tea")),
                List.of(am, answer(2, "Water")), List.of(am, answer(3, "One", "Two")))) {
            assertThrows(IllegalArgumentException.class, () -> SurveyResponses.validate(CONTENT, 1, "v1", entry(items)));
        }
        assertThrows(IllegalArgumentException.class, () -> answer(3, " "));
        assertThrows(IllegalArgumentException.class, () -> entry(List.of()));
    }

    @Test
    void deterministicDenominatorsMissingExcludedAndMultipleChoice() {
        var rows = new ArrayList<Submission>();
        for (int i = 0; i < 10; i++) {
            Answer first = answer(1, i < 4 ? "AM" : "PM");
            rows.add(entry(i == 0 ? List.of(first, answer(2, "Tea", "Coffee"), answer(3, "private")) : List.of(first)));
        }
        rows.add(entry(List.of(answer(1, "Invalid"))));
        var result = SurveyResponses.summarize(CONTENT, 1, "v1", rows);
        assertEquals(11, result.received());
        assertEquals(1, result.excluded());
        var first = result.questions().getFirst();
        assertEquals(10, first.denominator());
        assertEquals(4, first.options().getFirst().votes());
        assertEquals(new BigDecimal("40.00"), first.options().getFirst().percent());
        var second = result.questions().get(1);
        assertEquals(9, second.missing());
        assertEquals(1, second.denominator());
        for (var count : second.options()) assertEquals(new BigDecimal("100.00"), count.percent());
        assertEquals(List.of(), result.questions().getLast().options());
        assertEquals(result, SurveyResponses.summarize(CONTENT, 1, "v1", rows.reversed()));
    }

    @Test
    void noRespondentsMeansNoPercentage() {
        var result = SurveyResponses.summarize(CONTENT, 1, "v1", List.of());
        assertNull(result.questions().getFirst().options().getFirst().percent());
    }

    private static Answer answer(int index, String... values) { return new Answer(index, List.of(values)); }
    private static Submission entry(List<Answer> values) { return new Submission(UUID.randomUUID(), 1, "v1", true, values); }
}
