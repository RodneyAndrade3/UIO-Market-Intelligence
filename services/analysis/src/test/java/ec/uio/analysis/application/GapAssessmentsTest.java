package ec.uio.analysis.application;

import ec.uio.analysis.application.GapAssessments.Actor;
import ec.uio.analysis.application.GapAssessments.PrivateResourceNotFound;
import ec.uio.analysis.application.GapAssessments.Study;
import ec.uio.analysis.domain.GapAssessment;
import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Coverage;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Reference;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static ec.uio.analysis.Fixtures.CAFE;
import static ec.uio.analysis.Fixtures.KEY;
import static ec.uio.analysis.Fixtures.STUDY;
import static ec.uio.analysis.Fixtures.cut;
import static ec.uio.analysis.Fixtures.observation;
import static ec.uio.analysis.Fixtures.price;
import static ec.uio.analysis.domain.StudyCut.Topic.COMPETITION;
import static ec.uio.analysis.domain.StudyCut.Topic.CUSTOMERS;
import static ec.uio.analysis.domain.StudyCut.Topic.PRICES;
import static ec.uio.analysis.domain.StudyCut.Topic.PRODUCTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GapAssessmentsTest {
    private final UUID owner = UUID.randomUUID();
    private final Actor actor = new Actor(owner, true, true, true);
    private final Study study = new Study(owner, KEY);
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-03T00:00:00Z"), ZoneOffset.UTC);
    private final GapAssessments service = new GapAssessments(clock);

    @Test
    void recordsOwnerDecisionsWithoutRewritingTheDiagnosis() {
        var initial = service.assess(actor, study, cut());
        assertThrows(IllegalStateException.class, () -> service.start(actor, study, KEY, 1, CUSTOMERS));
        assertThrows(IllegalArgumentException.class, () -> service.edit(actor, study, KEY, 1, CUSTOMERS, " "));
        var edited = service.edit(actor, study, KEY, 1, CUSTOMERS, "Interview café customers");
        assertEquals(initial.recommendations().getFirst().gap(), edited.recommendations().getFirst().gap());
        assertEquals("Interview café customers", edited.recommendations().getFirst().action());
        assertThrows(IllegalStateException.class, () -> service.accept(actor, study, KEY, 1, CUSTOMERS));
        service.accept(actor, study, KEY, 2, CUSTOMERS);
        assertThrows(IllegalStateException.class, () -> service.edit(actor, study, KEY, 3, CUSTOMERS, "Change"));
        service.start(actor, study, KEY, 3, CUSTOMERS);
        assertThrows(IllegalArgumentException.class, () -> service.complete(actor, study, KEY, 4, CUSTOMERS, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.complete(actor, study, KEY, 4, CUSTOMERS, null, " "));
        var plan = service.complete(actor, study, KEY, 4, CUSTOMERS, null, "No volunteers");
        var actions = plan.recommendations().getFirst().decisions();
        assertEquals(List.of(State.PROPOSED, State.ACCEPTED, State.IN_PROGRESS, State.COMPLETED),
                actions.stream().map(GapAssessment.Decision::state).toList());
        assertEquals("No volunteers", actions.getLast().outcome());
        assertEquals(clock.instant(), actions.getLast().at());
        assertEquals(owner, actions.getLast().owner());
        assertThrows(IllegalStateException.class, () -> service.dismiss(actor, study, KEY, 5, CUSTOMERS));
        var dismissed = service.dismiss(actor, study, KEY, 5, PRODUCTS);
        assertEquals(dismissed, service.assess(actor, study, cut()));
        assertThrows(IllegalStateException.class, () -> service.accept(actor, study, KEY, 6, PRODUCTS));
    }

    @Test
    void completionOnlyLinksAnAcceptedObservationOfTheCorrectVersionAndTopic() {
        var known = price(1, 1, "coffee", BigDecimal.ZERO);
        var unknown = price(2, 2, "coffee", null);
        var product = observation(3, PRODUCTS, true, false, null);
        service.assess(actor, study, cut(known, unknown, product));
        service.accept(actor, study, KEY, 1, PRICES);
        service.start(actor, study, KEY, 2, PRICES);
        for (var invalid : List.of(unknown.evidence(), product.evidence(), new Reference(known.evidence().id(), 9),
                new Reference(UUID.randomUUID(), 1))) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.complete(actor, study, KEY, 3, PRICES, invalid, null));
        }
        var plan = service.complete(actor, study, KEY, 3, PRICES, known.evidence(), null);
        var done = plan.recommendations().stream().filter(r -> r.gap().topic() == PRICES).findFirst().orElseThrow();
        assertEquals(State.COMPLETED, done.state());
        assertEquals(known.evidence(), done.decisions().getLast().evidence());
    }

    @Test
    void changingEvidenceImmediatelyInvalidatesOpenWorkAndFencesReplays() {
        service.assess(actor, study, cut());
        service.accept(actor, study, KEY, 1, CUSTOMERS);
        service.dismiss(actor, study, KEY, 2, PRODUCTS);
        var nextKey = new Key(STUDY, 1, 3);
        var next = new Study(owner, nextKey);
        var prior = service.read(actor, next, KEY);
        assertTrue(prior.superseded());
        assertEquals(State.SUPERSEDED, prior.recommendations().getFirst().state());
        assertTrue(prior.recommendations().stream().anyMatch(r -> r.state() == State.DISMISSED));
        assertThrows(IllegalStateException.class, () -> service.start(actor, next, KEY, 3, CUSTOMERS));
        assertThrows(IllegalStateException.class, () -> service.assess(actor, study, cut()));
        var sample = observation(1, CUSTOMERS, true, false, null);
        var fresh = service.assess(actor, next, new StudyCut(nextKey, CAFE, List.of(sample)));
        assertFalse(fresh.superseded());
        assertFalse(fresh.recommendations().stream().anyMatch(r -> r.gap().topic() == CUSTOMERS));
        assertEquals(prior, service.read(actor, next, KEY));
        assertThrows(IllegalStateException.class, () -> service.assess(actor, next, new StudyCut(nextKey, CAFE, List.of())));
        var rollback = new Key(STUDY, 2, 2);
        assertThrows(IllegalStateException.class, () -> service.assess(actor, new Study(owner, rollback),
                new StudyCut(rollback, CAFE, List.of())));
        var changedStudy = new Key(STUDY, 2, 3);
        var updated = new Study(owner, changedStudy);
        service.assess(actor, updated, new StudyCut(changedStudy, CAFE, List.of(sample)));
        assertTrue(service.read(actor, updated, nextKey).superseded());
        assertThrows(IllegalStateException.class, () -> service.read(actor, next, nextKey));
    }

    @Test
    void geographicCoverageFollowsTheEvidenceVersion() {
        var partial = new Context("Review competition", COMPETITION, "cafeteria", "Pilot area", Coverage.PARTIAL);
        var complete = new Context("Review competition", COMPETITION, "cafeteria", "Pilot area", Coverage.COMPLETE);
        var rows = List.of(observation(1, COMPETITION, true, false, null));
        var initial = service.assess(actor, study, new StudyCut(KEY, partial, rows));
        assertTrue(initial.recommendations().stream().anyMatch(r -> r.gap().topic() == COMPETITION));
        assertThrows(IllegalStateException.class, () -> service.assess(actor, study, new StudyCut(KEY, complete, rows)));
        assertEquals(initial, service.read(actor, study, KEY));
        var next = new Study(owner, new Key(STUDY, KEY.studyVersion(), KEY.evidenceVersion() + 1));
        var updated = service.assess(actor, next, new StudyCut(next.current(), complete, rows));
        assertFalse(updated.recommendations().stream().anyMatch(r -> r.gap().topic() == COMPETITION));
        assertTrue(service.read(actor, next, KEY).superseded());
        var studyOnly = new Study(owner, new Key(STUDY, 2, next.current().evidenceVersion()));
        assertThrows(IllegalStateException.class, () -> service.assess(actor, studyOnly,
                new StudyCut(studyOnly.current(), partial, rows)));
    }

    @Test
    void rejectsForeignActorsAndWrongParentsEvenWhenTheOwnerHasBothStudies() {
        var original = service.assess(actor, study, cut());
        for (var invalid : List.of(new Actor(UUID.randomUUID(), true, true, true),
                new Actor(owner, false, true, true), new Actor(owner, true, false, true),
                new Actor(owner, true, true, false))) {
            assertThrows(PrivateResourceNotFound.class, () -> service.assess(invalid, study, cut()));
            assertThrows(PrivateResourceNotFound.class, () -> service.read(invalid, study, KEY));
            assertThrows(PrivateResourceNotFound.class, () -> service.accept(invalid, study, KEY, 1, CUSTOMERS));
        }
        var another = new Study(owner, new Key(UUID.randomUUID(), 1, 2));
        service.assess(actor, another, new StudyCut(another.current(), CAFE, List.of()));
        assertThrows(PrivateResourceNotFound.class, () -> service.read(actor, another, KEY));
        assertThrows(PrivateResourceNotFound.class, () -> service.assess(actor, another, cut()));
        assertThrows(PrivateResourceNotFound.class, () -> service.dismiss(actor, another, KEY, 1, CUSTOMERS));
        var stranger = new Actor(UUID.randomUUID(), true, true, true);
        var wrongOwner = new Study(stranger.accountId(), KEY);
        assertThrows(PrivateResourceNotFound.class, () -> service.read(stranger, wrongOwner, KEY));
        assertEquals(original, service.read(actor, study, KEY));
    }

    @Test
    void concurrentOwnerDecisionsHaveOneWinner() throws Exception {
        service.assess(actor, study, cut());
        Callable<Boolean> attempt = () -> {
            try {
                service.accept(actor, study, KEY, 1, CUSTOMERS);
                return true;
            } catch (IllegalStateException stale) {
                assertEquals("STALE_ASSESSMENT", stale.getMessage());
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            int successes = 0;
            for (var result : pool.invokeAll(Collections.nCopies(32, attempt))) {
                if (result.get()) successes++;
            }
            assertEquals(1, successes);
            assertEquals(2, service.read(actor, study, KEY).revision());
        }
    }

    @Test
    void boundedLocalLoadKeepsStudiesIsolated() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var requests = IntStream.range(0, 200).mapToObj(i -> pool.submit(() -> {
                var key = new Key(new UUID(10, i), 1, 0);
                var current = new Study(owner, key);
                service.assess(actor, current, new StudyCut(key, CAFE, List.of()));
                service.edit(actor, current, key, 1, CUSTOMERS, "Survey " + i);
                service.accept(actor, current, key, 2, CUSTOMERS);
                return service.read(actor, current, key).recommendations().getFirst().action();
            })).toList();
            for (int i = 0; i < requests.size(); i++) assertEquals("Survey " + i, requests.get(i).get());
        }
    }
}
