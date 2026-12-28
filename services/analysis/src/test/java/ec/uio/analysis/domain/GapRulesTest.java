package ec.uio.analysis.domain;

import ec.uio.analysis.domain.GapRules.Gap;
import ec.uio.analysis.domain.GapRules.Priority;
import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Coverage;
import ec.uio.analysis.domain.StudyCut.Observation;
import ec.uio.analysis.domain.StudyCut.Price;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static ec.uio.analysis.Fixtures.CAFE;
import static ec.uio.analysis.Fixtures.KEY;
import static ec.uio.analysis.Fixtures.cut;
import static ec.uio.analysis.Fixtures.observation;
import static ec.uio.analysis.Fixtures.price;
import static ec.uio.analysis.domain.StudyCut.Topic.COMPETITION;
import static ec.uio.analysis.domain.StudyCut.Topic.CUSTOMERS;
import static ec.uio.analysis.domain.StudyCut.Topic.PRICES;
import static ec.uio.analysis.domain.StudyCut.Topic.PRODUCTS;
import static ec.uio.analysis.domain.StudyCut.Topic.SUPPLIERS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GapRulesTest {
    private static final String LATTE = "latte-250ml-USD-tax-included-regular";
    private static final Observation ZERO = price(1, 1, LATTE, BigDecimal.ZERO);

    private static List<Topic> topics(StudyCut cut) {
        return GapRules.diagnose(cut).stream().map(Gap::topic).toList();
    }

    @Test
    void nearbyCafesDoNotEstablishDemandOrDemographics() {
        var nearby = observation(1, COMPETITION, true, false, null);
        var unverified = observation(2, CUSTOMERS, false, false, null);
        var cut = cut(nearby, unverified);
        assertEquals(List.of(nearby), cut.observations());
        assertEquals(List.of(CUSTOMERS, COMPETITION, PRICES, PRODUCTS, SUPPLIERS), topics(cut));
        var gaps = GapRules.diagnose(cut);
        var survey = gaps.getFirst();
        assertEquals(List.of("Local residents", "Local workers", "Coffee shop consumers"), survey.audienceHypotheses());
        assertTrue(survey.action().contains("survey"));
        assertTrue(survey.relatedEvidence().isEmpty());
        assertTrue(gaps.get(1).reason().contains("SYNTHETIC"));
        assertEquals(Priority.HIGH, gaps.get(2).priority());
        assertEquals(Priority.MEDIUM, gaps.get(3).priority());
        for (Gap gap : gaps) {
            assertFalse(gap.consequence().isBlank());
            assertFalse(gap.reason().isBlank());
            assertFalse(gap.suggestedSource().isBlank());
            assertFalse(gap.action().isBlank());
        }
    }

    @Test
    void aKnownZeroCanBeComparedButAnUnknownCannot() {
        var unknown = price(2, 2, LATTE, null);
        assertEquals("Not listed", unknown.price().unknownReason());
        assertTrue(topics(cut(ZERO, unknown)).contains(PRICES));
        assertTrue(topics(cut(ZERO, price(2, 1, LATTE, BigDecimal.ONE))).contains(PRICES));
        assertTrue(topics(cut(ZERO, price(2, 2, "latte-500ml", BigDecimal.ONE))).contains(PRICES));
        assertFalse(topics(cut(ZERO, price(2, 2, LATTE, BigDecimal.ONE))).contains(PRICES));
        var place = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new Price(place, LATTE, null, "  "));
        assertThrows(IllegalArgumentException.class, () -> new Price(place, LATTE, BigDecimal.ZERO, "unknown"));
        assertThrows(IllegalArgumentException.class, () -> new Price(place, LATTE, BigDecimal.ONE.negate(), null));
    }

    @Test
    void orderIsStableAndConflictsRetainReferencesAndLimitations() {
        var sample = observation(3, CUSTOMERS, true, true, null);
        var other = observation(2, CUSTOMERS, true, false, null);
        var a = GapAssessment.propose(cut(sample, ZERO, other));
        assertEquals(a, GapAssessment.propose(cut(other, ZERO, sample)));
        var gap = a.recommendations().getFirst().gap();
        assertTrue(gap.reason().contains("conflict"));
        assertEquals(List.of(other.evidence(), sample.evidence()), gap.relatedEvidence());
        assertEquals("Convenience sample, 3 respondents", a.cut().observations().getLast().limitation());
        assertEquals("Synthetic, owner display only", a.cut().observations().getLast().sourceRights());
        assertThrows(UnsupportedOperationException.class, a.cut().observations()::clear);
        assertThrows(UnsupportedOperationException.class, gap.relatedEvidence()::clear);
    }

    @Test
    void completeCoverageAndObservationsNeedNoFabricatedRecommendations() {
        var context = new Context("Review suppliers", SUPPLIERS, "bakery", "Test area", Coverage.COMPLETE);
        var complete = new StudyCut(KEY, context, List.of(ZERO, price(2, 2, LATTE, BigDecimal.ONE),
                observation(3, CUSTOMERS, true, false, null), observation(4, COMPETITION, true, false, null),
                observation(5, PRODUCTS, true, false, null), observation(6, SUPPLIERS, true, false, null)));
        assertTrue(topics(complete).isEmpty());
        assertEquals(List.of(CUSTOMERS, SUPPLIERS, COMPETITION, PRODUCTS, PRICES),
                topics(new StudyCut(KEY, context, List.of())));
    }

    @Test
    void rejectsMixedStudiesAndDuplicateEvidence() {
        assertThrows(IllegalArgumentException.class, () -> cut(ZERO, ZERO));
        var anotherStudy = new StudyCut.Key(UUID.randomUUID(), 2, 3);
        assertThrows(IllegalArgumentException.class, () -> new StudyCut(anotherStudy, CAFE, List.of(ZERO)));
    }
}
