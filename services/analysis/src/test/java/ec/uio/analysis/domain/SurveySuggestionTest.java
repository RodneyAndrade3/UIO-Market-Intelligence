package ec.uio.analysis.domain;

import ec.uio.analysis.domain.GapAssessment.Decision;
import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static ec.uio.analysis.Fixtures.CAFE;
import static ec.uio.analysis.Fixtures.KEY;
import static ec.uio.analysis.Fixtures.cut;
import static ec.uio.analysis.Fixtures.observation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurveySuggestionTest {
    private static final UUID OWNER = new UUID(0, 2);

    private static GapAssessment decide(GapAssessment plan, Topic topic, State state) {
        String outcome = state == State.COMPLETED ? "Interviews completed" : null;
        return plan.decide(plan.revision(), topic, new Decision(OWNER, Instant.EPOCH, state, null, null, outcome));
    }

    @Test
    void requiresAcceptanceOfTheCustomerGapInTheCurrentCafePlan() {
        var plan = GapAssessment.propose(cut());
        assertTrue(SurveySuggestion.from(plan).isEmpty());
        assertTrue(SurveySuggestion.from(decide(plan, Topic.PRICES, State.ACCEPTED)).isEmpty());
        assertTrue(SurveySuggestion.from(decide(plan, Topic.CUSTOMERS, State.DISMISSED)).isEmpty());
        var accepted = decide(plan, Topic.CUSTOMERS, State.ACCEPTED);
        var suggestion = SurveySuggestion.from(accepted).orElseThrow();
        var started = decide(accepted, Topic.CUSTOMERS, State.IN_PROGRESS);
        assertEquals(suggestion, SurveySuggestion.from(started).orElseThrow());
        assertTrue(SurveySuggestion.from(accepted.supersede()).isEmpty());
        assertTrue(SurveySuggestion.from(decide(started, Topic.CUSTOMERS, State.COMPLETED)).isEmpty());
    }

    @Test
    void omitsTheTemplateForOtherActivitiesOrWhenCustomerEvidenceClosesTheGap() {
        var context = new Context(CAFE.objective(), CAFE.focus(), "retail", CAFE.area(), CAFE.coverage());
        var other = GapAssessment.propose(new StudyCut(KEY, context, List.of()));
        assertTrue(SurveySuggestion.from(decide(other, Topic.CUSTOMERS, State.ACCEPTED)).isEmpty());
        var supported = GapAssessment.propose(cut(observation(1, Topic.CUSTOMERS, true, false, null)));
        assertTrue(SurveySuggestion.from(supported).isEmpty());
    }

    @Test
    void suggestsAnEditableQuestionnaireWithoutInventingSampleTargetsOrDemand() {
        var accepted = decide(GapAssessment.propose(cut()), Topic.CUSTOMERS, State.ACCEPTED);
        var draft = SurveySuggestion.from(accepted).orElseThrow();
        assertEquals(2, draft.questions().size());
        var frequency = draft.questions().getFirst();
        assertEquals("SINGLE_CHOICE", frequency.type());
        assertTrue(frequency.options().contains("Ninguna"));
        assertTrue(frequency.options().contains("No recuerdo"));
        var preferences = draft.questions().getLast();
        assertEquals("TEXT", preferences.type());
        assertTrue(preferences.options().isEmpty());
        assertFalse(draft.questions().stream().anyMatch(SurveySuggestion.Question::mandatory));
        assertNull(draft.recruitment().responseTarget());
        assertTrue(draft.recruitment().samplingRationale().contains("conveniencia"));
        assertTrue(accepted.cut().observations().isEmpty());
    }
}
