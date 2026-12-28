package ec.uio.reports.application;

import ec.uio.reports.application.ReportRevisions.Expected;
import ec.uio.reports.application.ReportRevisions.Revision;
import ec.uio.reports.application.ReportRevisions.Status;
import ec.uio.reports.domain.Report;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.Note;
import ec.uio.reports.domain.Report.PrivateResourceNotFound;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Finding;
import ec.uio.reports.domain.StudySnapshot.Kind;
import ec.uio.reports.domain.StudySnapshot.Source;
import ec.uio.reports.domain.StudySnapshot.Study;
import ec.uio.reports.domain.StudySnapshot.Topic;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportRevisionsTest {
    private final Instant now = Instant.parse("2026-06-12T15:30:00.123456Z");
    private final Actor owner = new Actor(UUID.randomUUID(), true, true, true);
    private final Cut cut = new Cut(UUID.randomUUID(), 2, 7, now.minusSeconds(3600));
    private final Study study = new Study(UUID.randomUUID(), owner.accountId(), cut);
    private final ReportRevisions reports = new ReportRevisions(Clock.fixed(now, ZoneOffset.UTC));
    private final Revision draft = reports.create(owner, study, snapshot(study));
    private final UUID id = draft.content().reportId();

    private StudySnapshot snapshot(Study scope) {
        var source = new Source("synthetic:shop", "v1", LocalDate.of(2026, 6, 11), "Owner only");
        var shop = new Finding(Kind.OBSERVATION, "Café | Norte", source, null);
        return new StudySnapshot(scope, "Synthetic 500 m", List.of("One site"), Map.of(Topic.COMPETITION, List.of(shop)));
    }

    @Test
    void reviewBindsTheDisplayedDraftAndEditPreservesApprovedHistory() {
        assertEquals(Status.DRAFT, draft.status());
        assertEquals(draft, reports.read(owner, study, id, 1));
        assertTrue(draft.digest().matches("[0-9a-f]{64}"));
        var approved = reports.review(owner, study, id, draft.expected(), true);
        assertEquals(Status.REVIEWED, approved.status());
        assertEquals(owner.accountId(), approved.review().reviewerId());
        assertEquals(now, approved.review().reviewedAt());
        assertEquals(draft.expected(), approved.review().approved());
        assertEquals(draft.content(), approved.content());
        assertThrows(IllegalStateException.class, () -> reports.review(owner, study, id, approved.expected(), true));

        var notes = List.of(new Note(Topic.COMPETITION, "Revisit during peak hours"));
        var edited = reports.edit(owner, study, id, approved.expected(), notes);
        assertEquals(Status.DRAFT, edited.status());
        assertNull(edited.review());
        assertEquals(2, edited.content().version());
        assertNotEquals(approved.content().revisionId(), edited.content().revisionId());
        assertNotEquals(approved.digest(), edited.digest());
        assertEquals(approved.content().sections(), edited.content().sections());
        assertEquals(notes, edited.content().humanEdits());
        assertEquals(approved, reports.read(owner, study, id, 1));
        assertEquals(edited, reports.read(owner, study, id, 2));
        assertThrows(IllegalStateException.class, () -> reports.review(owner, study, id, approved.expected(), true));
        assertThrows(IllegalStateException.class, () -> reports.edit(owner, study, id, approved.expected(), notes));
    }

    @Test
    void rejectsChangedDigestVersionIdentityOrMissingConfirmation() {
        Expected expected = draft.expected();
        for (var invalid : List.of(new Expected(UUID.randomUUID(), 1, expected.digest()),
                new Expected(expected.revisionId(), 2, expected.digest()),
                new Expected(expected.revisionId(), 1, "0".repeat(64)))) {
            assertThrows(IllegalStateException.class, () -> reports.review(owner, study, id, invalid, true));
            assertThrows(IllegalStateException.class, () -> reports.edit(owner, study, id, invalid, List.of()));
        }
        assertThrows(IllegalStateException.class, () -> reports.review(owner, study, id, expected, false));
        assertEquals(draft, reports.read(owner, study, id, 1));
    }

    @Test
    void digestMatchesIndependentlyEncodedUtf8Json() {
        Study fixed = new Study(new UUID(0, 1), new UUID(0, 2), new Cut(new UUID(0, 3), 2, 7, now));
        Report r = draft.content();
        var vector = new Report(new UUID(0, 4), new UUID(0, 5), 1, fixed, r.geographicCoverage(),
                r.geographicCaution(), r.limitations(), r.sections(), r.humanEdits());
        // Generated independently with Python json.dumps, sorted keys, compact separators and ensure_ascii=False.
        assertEquals("148fab7fe7d899a3b4c231b35701131610936df0f85fca20b87a2e0fc6a62278",
                ReportRevisions.digest(vector));
    }

    @Test
    void digestCoversVisibleTextEvenWhenEveryIdentifierIsUnchanged() {
        Report r = draft.content();
        assertEquals(draft.digest(), ReportRevisions.digest(r));
        var changed = new Report(r.reportId(), r.revisionId(), r.version(), r.study(), r.geographicCoverage(),
                r.geographicCaution(), r.limitations(), r.sections(), List.of(new Note(Topic.RISKS, "Revisar café\n|")));
        assertNotEquals(draft.digest(), ReportRevisions.digest(changed));
    }

    @Test
    void checksActorStoredOwnerAndParentOnEveryOperation() {
        var other = new Actor(UUID.randomUUID(), true, true, true);
        for (var actor : List.of(other, new Actor(owner.accountId(), false, true, true),
                new Actor(owner.accountId(), true, false, true), new Actor(owner.accountId(), true, true, false))) {
            denyAccess(actor, study);
        }
        denyAccess(other, new Study(study.id(), other.accountId(), cut));
        denyAccess(owner, new Study(UUID.randomUUID(), owner.accountId(), cut));
        assertThrows(PrivateResourceNotFound.class, () -> reports.read(owner, study, UUID.randomUUID(), 1));
        assertThrows(PrivateResourceNotFound.class, () -> reports.read(owner, study, id, 2));
    }

    private void denyAccess(Actor actor, Study scope) {
        assertThrows(PrivateResourceNotFound.class, () -> reports.create(actor, scope, snapshot(study)));
        assertThrows(PrivateResourceNotFound.class, () -> reports.read(actor, scope, id, 1));
        assertThrows(PrivateResourceNotFound.class, () -> reports.edit(actor, scope, id, draft.expected(), List.of()));
        assertThrows(PrivateResourceNotFound.class, () -> reports.review(actor, scope, id, draft.expected(), true));
    }

    @Test
    void refusesReusingASnapshotIdForDifferentEvidenceOrMetadata() {
        var changed = new StudySnapshot(study, "Synthetic 500 m", List.of("One site"), Map.of());
        assertThrows(IllegalStateException.class, () -> reports.create(owner, study, changed));
        var newMetadata = new Study(study.id(), owner.accountId(), new Cut(cut.snapshotId(), 3, 7, now));
        assertThrows(IllegalStateException.class, () -> reports.create(owner, newMetadata, snapshot(newMetadata)));
        assertEquals(draft, reports.read(owner, study, id, 1));
    }

    @Test
    void newerCutInvalidatesOldWritesAndReplayButLeavesHistoryReadable() {
        Study newer = new Study(study.id(), owner.accountId(), new Cut(UUID.randomUUID(), 2, 8, now));
        var current = reports.create(owner, newer, snapshot(newer));
        assertThrows(IllegalStateException.class, () -> reports.create(owner, newer, snapshot(study)));
        assertThrows(IllegalStateException.class, () -> reports.create(owner, study, snapshot(study)));
        assertEquals(draft, reports.read(owner, newer, id, 1));
        assertEquals(draft, reports.read(owner, study, id, 1));
        for (Study scope : List.of(newer, study)) {
            assertThrows(IllegalStateException.class, () -> reports.review(owner, scope, id, draft.expected(), true));
            assertThrows(IllegalStateException.class, () -> reports.edit(owner, scope, id, draft.expected(), List.of()));
        }
        assertEquals(Status.REVIEWED, reports.review(owner, newer, current.content().reportId(),
                current.expected(), true).status());
    }

    @Test
    void authoritativeReadAlonePreventsReplayingAnOlderStudyVersion() {
        var newer = new Study(study.id(), owner.accountId(), new Cut(UUID.randomUUID(), 3, 7, cut.cutoff()));
        assertEquals(draft, reports.read(owner, newer, id, 1));
        assertThrows(IllegalStateException.class, () -> reports.review(owner, study, id, draft.expected(), true));
    }

    @Test
    void concurrentRetriesRecordOnlyOneReview() throws Exception {
        Callable<Boolean> attempt = () -> {
            try {
                reports.review(owner, study, id, draft.expected(), true);
                return true;
            } catch (IllegalStateException rejected) {
                assertEquals("ALREADY_REVIEWED", rejected.getMessage());
                return false;
            }
        };
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = pool.invokeAll(IntStream.range(0, 64).mapToObj(i -> attempt).toList());
            int successes = 0;
            for (var result : results) if (result.get()) successes++;
            assertEquals(1, successes);
        }
        assertEquals(Status.REVIEWED, reports.read(owner, study, id, 1).status());
    }
}
