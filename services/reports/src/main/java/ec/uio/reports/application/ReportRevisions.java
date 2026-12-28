package ec.uio.reports.application;

import ec.uio.reports.domain.Report;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.Note;
import ec.uio.reports.domain.Report.PrivateResourceNotFound;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Study;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** Single-process use cases. Each call needs a verified actor and fresh authoritative study scope. */
public final class ReportRevisions {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .disable(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST).build();

    public enum Status { DRAFT, REVIEWED }

    public record Expected(UUID revisionId, long version, String digest) {}
    public record Review(UUID reviewerId, Instant reviewedAt, Expected approved) {}

    public record Revision(Report content, String digest, Review review) {
        public Status status() {
            return review == null ? Status.DRAFT : Status.REVIEWED;
        }

        public Expected expected() {
            return new Expected(content.revisionId(), content.version(), digest);
        }

        private static Revision draft(Report report) {
            return new Revision(report, ReportRevisions.digest(report), null);
        }
    }

    private final Clock clock;
    private final Map<UUID, StudySnapshot> snapshots = new HashMap<>();
    private final Map<UUID, Cut> latestCuts = new HashMap<>();
    private final Map<UUID, List<Revision>> history = new HashMap<>();

    public ReportRevisions(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public synchronized Revision create(Actor actor, Study current, StudySnapshot snapshot) {
        Report.requireOwner(actor, current, snapshot.study());
        UUID snapshotId = current.cut().snapshotId();
        var existing = snapshots.get(snapshotId);
        if (existing != null && !existing.equals(snapshot)) throw new IllegalStateException("SNAPSHOT_CONFLICT");
        requireFresh(current);
        Revision draft = Revision.draft(Report.compose(actor, current, snapshot));
        snapshots.putIfAbsent(snapshotId, snapshot);
        history.put(draft.content().reportId(), new ArrayList<>(List.of(draft)));
        return draft;
    }

    public synchronized Revision read(Actor actor, Study current, UUID reportId, long version) {
        var revisions = ownedHistory(actor, current, reportId);
        if (version < 1 || version > revisions.size()) throw new PrivateResourceNotFound();
        observe(current);
        return revisions.get((int) version - 1);
    }

    /** Replace only the owner's notes. The new draft never inherits approval. */
    public synchronized Revision edit(Actor actor, Study current, UUID reportId, Expected expected, List<Note> edits) {
        var revisions = ownedHistory(actor, current, reportId);
        Revision latest = requireLatest(actor, current, revisions, expected);
        Revision draft = Revision.draft(latest.content().edit(actor, current, edits));
        revisions.add(draft);
        return draft;
    }

    public synchronized Revision review(Actor actor, Study current, UUID reportId, Expected expected,
                                        boolean confirmed) {
        var revisions = ownedHistory(actor, current, reportId);
        Revision draft = requireLatest(actor, current, revisions, expected);
        if (!confirmed) throw new IllegalStateException("REVIEW_NOT_CONFIRMED");
        if (draft.review() != null) throw new IllegalStateException("ALREADY_REVIEWED");
        Instant now = clock.instant();
        if (now.isBefore(current.cut().cutoff())) throw new IllegalStateException("FUTURE_CUT");
        var review = new Review(actor.accountId(), now, draft.expected());
        var reviewed = new Revision(draft.content(), draft.digest(), review);
        revisions.set(revisions.size() - 1, reviewed);
        return reviewed;
    }

    private List<Revision> ownedHistory(Actor actor, Study current, UUID reportId) {
        var revisions = history.get(reportId);
        if (revisions == null) throw new PrivateResourceNotFound();
        Report.requireOwner(actor, current, revisions.getLast().content().study());
        return revisions;
    }

    // A trusted lookup can advance the known cut even when the requested report is historical.
    private boolean observe(Study current) {
        Cut cut = current.cut();
        Cut previous = latestCuts.get(current.id());
        if (cut.cutoff().isAfter(clock.instant())) return false;
        if (previous != null && !cut.equals(previous) && !cut.supersedes(previous)) return false;
        latestCuts.put(current.id(), cut);
        return true;
    }

    private void requireFresh(Study current) {
        if (!observe(current)) throw new IllegalStateException("INVALID_OR_STALE_CUT");
    }

    private Revision requireLatest(Actor actor, Study current, List<Revision> revisions, Expected expected) {
        Revision latest = revisions.getLast();
        requireFresh(current);
        Report.requireCurrent(actor, current, latest.content().study());
        if (!latest.expected().equals(expected) || !latest.digest().equals(digest(latest.content()))) {
            throw new IllegalStateException("STALE_REVISION");
        }
        return latest;
    }

    // Ordered lists and sorted record properties make the UTF-8 representation reproducible.
    static String digest(Report report) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(report);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
