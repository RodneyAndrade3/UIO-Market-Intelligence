package ec.uio.reports.domain;

import ec.uio.reports.domain.StudySnapshot.Finding;
import ec.uio.reports.domain.StudySnapshot.Study;
import ec.uio.reports.domain.StudySnapshot.Topic;
import java.io.Serial;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** The complete content presented to the reviewer. Status and review metadata live outside the digest. */
public record Report(UUID reportId, UUID revisionId, long version, Study study, String geographicCoverage,
                     String geographicCaution, List<String> limitations, List<Section> sections, List<Note> humanEdits) {
    private static final String CAUTION =
            "Place proximity does not establish demographic composition or purchasing demand.";

    public record Actor(UUID accountId, boolean active, boolean verified, boolean studyOwner) {}

    public static final class PrivateResourceNotFound extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;

        public PrivateResourceNotFound() { super("Resource not found"); }
    }

    public record Section(Topic topic, List<Finding> findings, boolean missing) {
        public Section {
            Objects.requireNonNull(topic);
            findings = List.copyOf(findings);
            if (missing != findings.isEmpty()) throw new IllegalArgumentException("INVALID_MISSING_FLAG");
        }
    }

    public record Note(Topic topic, String text) {
        public Note {
            Objects.requireNonNull(topic);
            text = StudySnapshot.required(text);
        }
    }

    public Report {
        Objects.requireNonNull(reportId);
        Objects.requireNonNull(revisionId);
        Objects.requireNonNull(study);
        if (version < 1) throw new IllegalArgumentException("INVALID_VERSION");
        limitations = List.copyOf(limitations);
        sections = List.copyOf(sections);
        humanEdits = List.copyOf(humanEdits);
    }

    public static Report compose(Actor actor, Study current, StudySnapshot snapshot) {
        requireCurrent(actor, current, snapshot.study());
        List<Section> sections = Arrays.stream(Topic.values()).map(topic -> {
            var findings = snapshot.findings().getOrDefault(topic, List.of());
            return new Section(topic, findings, findings.isEmpty());
        }).toList();
        return new Report(UUID.randomUUID(), UUID.randomUUID(), 1, current, snapshot.geographicCoverage(),
                CAUTION, snapshot.limitations(), sections, List.of());
    }

    public Report edit(Actor actor, Study current, List<Note> edits) {
        requireCurrent(actor, current, study);
        return new Report(reportId, UUID.randomUUID(), Math.incrementExact(version), study, geographicCoverage,
                geographicCaution, limitations, sections, edits);
    }

    public static void requireCurrent(Actor actor, Study current, Study stored) {
        requireOwner(actor, current, stored);
        if (!current.cut().equals(stored.cut())) throw new IllegalStateException("STALE_CUT");
    }

    public static void requireOwner(Actor actor, Study current, Study stored) {
        if (actor == null || current == null || stored == null || !actor.active() || !actor.verified()
                || !actor.studyOwner() || !current.ownerAccountId().equals(actor.accountId())
                || !current.ownerAccountId().equals(stored.ownerAccountId()) || !current.id().equals(stored.id())) {
            throw new PrivateResourceNotFound();
        }
    }
}
