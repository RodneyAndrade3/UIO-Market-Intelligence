package ec.uio.surveys.domain;

import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.AnswerType;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Question;
import ec.uio.surveys.domain.Questionnaire.RecruitmentPlan;
import ec.uio.surveys.domain.Questionnaire.Study;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QuestionnaireTest {
    private static final Actor OWNER = new Actor(UUID.randomUUID(), true, true, true);
    private static final Study STUDY = new Study(UUID.randomUUID(), OWNER.accountId());
    private static final Instant WHEN = Instant.parse("2026-12-01T12:00:00Z");
    private static final UUID ID = UUID.randomUUID();
    private static final RecruitmentPlan PLAN = new RecruitmentPlan("Coffee shop customers", "In person", null, null);
    private static final Question VISITS = new Question("How often do you visit?", "Understand visit frequency",
            "Compare occasional and regular customers", AnswerType.TEXT, List.of(), true);
    private static final Content READY = new Content("Coffee", List.of(VISITS), PLAN);
    private final Questionnaire draft = Questionnaire.draft(OWNER, STUDY, ID, READY);

    @Test
    void ownerApprovesExactlyTheReviewedRevision() {
        var empty = Questionnaire.draft(OWNER, STUDY, ID, new Content("Coffee", List.of(), null));
        var edited = empty.edit(OWNER, STUDY, 1, READY);
        var result = edited.approve(OWNER, STUDY, 2, true, WHEN).read(OWNER, STUDY);
        assertEquals(ID, result.id());
        assertEquals(STUDY.id(), result.studyId());
        assertEquals(2, result.version());
        assertEquals(READY, result.content());
        assertEquals(new Questionnaire.Approval(OWNER.accountId(), WHEN), result.approval());
        assertNull(edited.read(OWNER, STUDY).approval());
        assertEquals(List.of(), empty.read(OWNER, STUDY).content().questions());
    }

    @Test
    void editsAndApprovalRejectStaleVersions() {
        var updated = draft.edit(OWNER, STUDY, 1, new Content("Revised", READY.questions(), PLAN));
        assertThrows(IllegalStateException.class, () -> updated.edit(OWNER, STUDY, 1, READY));
        assertThrows(IllegalStateException.class, () -> updated.approve(OWNER, STUDY, 1, true, WHEN));
        assertThrows(IllegalStateException.class, () -> updated.approve(OWNER, STUDY, 2, false, WHEN));
    }

    @Test
    void approvalFreezesBothContentAndApprover() {
        var prompts = new ArrayList<>(READY.questions());
        var content = new Content("Coffee", prompts, PLAN);
        var approved = draft.edit(OWNER, STUDY, 1, content).approve(OWNER, STUDY, 2, true, WHEN);
        prompts.clear();
        assertEquals(READY, approved.read(OWNER, STUDY).content());
        assertThrows(UnsupportedOperationException.class, () -> content.questions().clear());
        assertThrows(IllegalStateException.class, () -> approved.edit(OWNER, STUDY, 2, READY));
        assertThrows(IllegalStateException.class, () -> approved.approve(OWNER, STUDY, 2, true, WHEN.plusSeconds(1)));
    }

    @Test
    void incompleteDraftCannotBeApproved() {
        for (Content incomplete : List.of(new Content("Coffee", List.of(), PLAN),
                                          new Content("Coffee", READY.questions(), null))) {
            var pending = draft.edit(OWNER, STUDY, 1, incomplete);
            assertThrows(IllegalStateException.class, () -> pending.approve(OWNER, STUDY, 2, true, WHEN));
        }
    }

    @Test
    void rejectsBlankPromptsAndMissingRecruitmentDetails() {
        assertThrows(IllegalArgumentException.class, () -> new Question(" ", "Goal", "Reason", AnswerType.TEXT, List.of(), false));
        assertThrows(IllegalArgumentException.class, () -> new RecruitmentPlan("Customers", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RecruitmentPlan(" ", "In person", null, null));
    }

    @Test
    void acceptsTwentyQuestionsAndRejectsTwentyOne() {
        var full = new Content("Coffee", Collections.nCopies(20, VISITS), PLAN);
        var approved = draft.edit(OWNER, STUDY, 1, full).approve(OWNER, STUDY, 2, true, WHEN);
        assertEquals(20, approved.read(OWNER, STUDY).content().questions().size());
        assertThrows(IllegalArgumentException.class, () -> new Content("Coffee", Collections.nCopies(21, VISITS), PLAN));
    }

    @Test
    void targetsRequirePositiveCountsAndSamplingRationale() {
        assertThrows(IllegalArgumentException.class, () -> new RecruitmentPlan("Students", "In person", 5, null));
        assertThrows(IllegalArgumentException.class, () -> new RecruitmentPlan("Students", "In person", 5, " "));
        assertThrows(IllegalArgumentException.class, () -> new RecruitmentPlan("Students", "In person", 0, "Trial"));
        var plan = new RecruitmentPlan("Students", "In person", 5, "Test one customer per weekday");
        assertEquals(5, plan.responseTarget());
    }

    @Test
    void targetCannotExceedTheQuestionnaireResponseLimit() {
        var plan = new RecruitmentPlan("Students", "In person", 500, "50 interviews per day for ten days");
        assertEquals(500, plan.responseTarget());
        assertThrows(IllegalArgumentException.class, () ->
                new RecruitmentPlan("Students", "In person", 501, "Additional interview"));
    }

    @Test
    void choiceQuestionsPreserveRequirednessAndImmutableOptions() {
        for (var type : List.of(AnswerType.SINGLE_CHOICE, AnswerType.MULTIPLE_CHOICE)) {
            var options = new ArrayList<>(List.of("Morning", "Evening"));
            var q = new Question("When?", "Identify demand", "Plan shifts", type, options, false);
            options.clear();
            assertEquals(List.of("Morning", "Evening"), q.options());
            assertEquals(false, q.mandatory());
            for (var invalid : List.of(List.of("One"), List.of("One", " One "), List.of("One", " "))) {
                assertThrows(IllegalArgumentException.class, () -> new Question("Q", "P", "R", type, invalid, true));
            }
        }
    }

    @Test
    void everyQuestionRequiresPurposeRationaleAndMatchingType() {
        assertThrows(IllegalArgumentException.class, () -> new Question("Q", " ", "R", AnswerType.TEXT, List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> new Question("Q", "P", null, AnswerType.TEXT, List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> new Question("Q", "P", "R", null, List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> new Question("Q", "P", "R", AnswerType.TEXT, List.of("A"), true));
    }

    static Stream<Actor> unauthorized() {
        return Stream.of(null, new Actor(UUID.randomUUID(), true, true, true),
                new Actor(OWNER.accountId(), false, true, true),
                new Actor(OWNER.accountId(), true, false, true),
                new Actor(OWNER.accountId(), true, true, false));
    }

    @ParameterizedTest
    @MethodSource("unauthorized")
    void unauthorizedActorCannotCreateReadEditOrApprove(Actor actor) {
        assertThrows(PrivateResourceNotFound.class, () -> Questionnaire.draft(actor, STUDY, ID, READY));
        assertThrows(PrivateResourceNotFound.class, () -> draft.read(actor, STUDY));
        assertThrows(PrivateResourceNotFound.class, () -> draft.edit(actor, STUDY, 1, READY));
        assertThrows(PrivateResourceNotFound.class, () -> draft.approve(actor, STUDY, 1, true, WHEN));
    }

    @Test
    void wrongParentHiddenEvenForSameOwnerAndStaleVersion() {
        var other = new Study(UUID.randomUUID(), OWNER.accountId());
        assertThrows(PrivateResourceNotFound.class, () -> draft.read(OWNER, other));
        assertThrows(PrivateResourceNotFound.class, () -> draft.edit(OWNER, other, 1, READY));
        assertThrows(PrivateResourceNotFound.class, () -> draft.approve(OWNER, other, 99, true, WHEN));
        assertThrows(PrivateResourceNotFound.class, () -> draft.approve(OWNER, null, 1, true, WHEN));
    }
}
