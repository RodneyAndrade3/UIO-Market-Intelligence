package ec.uio.reports.domain;

import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.Note;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Finding;
import ec.uio.reports.domain.StudySnapshot.Kind;
import ec.uio.reports.domain.StudySnapshot.Sample;
import ec.uio.reports.domain.StudySnapshot.Source;
import ec.uio.reports.domain.StudySnapshot.Study;
import ec.uio.reports.domain.StudySnapshot.Topic;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportTest {
    private final Actor actor = new Actor(UUID.randomUUID(), true, true, true);
    private final Cut cut = new Cut(UUID.randomUUID(), 2, 7, Instant.parse("2026-06-10T12:00:00Z"));
    private final Study study = new Study(UUID.randomUUID(), actor.accountId(), cut);
    private final Source source = new Source("synthetic:field-notes", "v2", LocalDate.of(2026, 6, 9), "Owner use");
    private final Finding hypothesis = new Finding(Kind.AUDIENCE_HYPOTHESIS, "Students nearby?", source, null);

    private StudySnapshot snapshot(Map<Topic, List<Finding>> findings) {
        return new StudySnapshot(study, "Synthetic Quito pilot, 500 m", List.of("No evening visits"), findings);
    }

    @Test
    void preservesSourcesUnknownsConflictsAndPerResultSamples() {
        var missing = new Finding(Kind.MISSING_COMMERCIAL_VALUE, "Tax treatment unknown", source, null);
        var conflict = new Finding(Kind.CONFLICT, "Window and shelf prices differ", source, null);
        var survey = new Source("synthetic:survey", "v3", source.observedOn(), "Aggregates only");
        var result = new Finding(Kind.SURVEY_RESULT, "Two prefer coffee", survey,
                new Sample(3, "Convenience sample"));
        var snapshot = snapshot(Map.of(Topic.BUSINESS, List.of(hypothesis),
                Topic.PRICES, List.of(missing, conflict), Topic.SURVEYS, List.of(result)));
        Report report = Report.compose(actor, study, snapshot);
        assertEquals(study, report.study());
        assertEquals(snapshot.geographicCoverage(), report.geographicCoverage());
        assertEquals(snapshot.limitations(), report.limitations());
        assertTrue(report.geographicCaution().contains("does not establish demographic composition or purchasing demand"));
        assertEquals(List.of(Topic.values()), report.sections().stream().map(Report.Section::topic).toList());
        assertEquals(11, report.sections().size());
        for (var section : report.sections()) {
            assertEquals(snapshot.findings().getOrDefault(section.topic(), List.of()), section.findings());
            assertEquals(!snapshot.findings().containsKey(section.topic()), section.missing());
        }
    }

    @Test
    void emptyCutReportsMissingSectionsEvenWithHumanCommentary() {
        var report = Report.compose(actor, study, snapshot(Map.of()));
        var notes = new ArrayList<>(List.of(new Note(Topic.PRICES, "Ask for quotes")));
        var edited = report.edit(actor, study, notes);
        notes.clear();
        assertTrue(edited.sections().stream().allMatch(Report.Section::missing));
        assertTrue(edited.sections().stream().allMatch(section -> section.findings().isEmpty()));
        assertTrue(report.humanEdits().isEmpty());
        assertFalse(edited.humanEdits().isEmpty());
        assertThrows(UnsupportedOperationException.class, edited.humanEdits()::clear);
    }

    @Test
    void freezesNestedEvidenceBeforeComposition() {
        var input = new EnumMap<Topic, List<Finding>>(Topic.class);
        var observations = new ArrayList<>(List.of(hypothesis));
        input.put(Topic.BUSINESS, observations);
        var snapshot = snapshot(input);
        input.clear();
        observations.clear();
        Report report = Report.compose(actor, study, snapshot);
        assertEquals(List.of(hypothesis), report.sections().getFirst().findings());
        assertThrows(UnsupportedOperationException.class, report.sections()::clear);
        assertThrows(UnsupportedOperationException.class, report.sections().getFirst().findings()::clear);
        assertThrows(UnsupportedOperationException.class, report.limitations()::clear);
    }

    @Test
    void preventsHypothesesFromBecomingRespondents() {
        assertThrows(IllegalArgumentException.class, () -> snapshot(Map.of(Topic.SURVEYS, List.of(hypothesis))));
        assertThrows(IllegalArgumentException.class, () -> new Finding(Kind.AUDIENCE_HYPOTHESIS,
                "Students", source, new Sample(12, "Target")));
        assertThrows(IllegalArgumentException.class, () -> new Finding(Kind.SURVEY_RESULT, "Coffee", source, null));
        assertThrows(IllegalArgumentException.class, () -> new Sample(0, "No participants"));
        assertThrows(IllegalArgumentException.class, () -> new Sample(12, " "));
    }

    @Test
    void rejectsIncompleteProvenanceAndFutureObservations() {
        assertThrows(IllegalArgumentException.class, () -> new Source("x", "v1", source.observedOn(), ""));
        assertThrows(IllegalArgumentException.class, () -> new Source("x", " ", source.observedOn(), "Private"));
        assertThrows(IllegalArgumentException.class, () -> new Cut(UUID.randomUUID(), 0, 7, cut.cutoff()));
        assertThrows(IllegalArgumentException.class, () -> new Cut(UUID.randomUUID(), 1, -1, cut.cutoff()));
        var later = new Source("x", "v1", LocalDate.of(2026, 6, 11), "Private");
        var observation = new Finding(Kind.OBSERVATION, "One shop", later, null);
        assertThrows(IllegalArgumentException.class, () -> snapshot(Map.of(Topic.COMPETITION, List.of(observation))));
    }
}
