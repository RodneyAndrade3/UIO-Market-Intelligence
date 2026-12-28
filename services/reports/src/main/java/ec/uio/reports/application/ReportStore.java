package ec.uio.reports.application;

import ec.uio.reports.application.ReportRevisions.Expected;
import ec.uio.reports.application.ReportRevisions.Review;
import ec.uio.reports.application.ReportRevisions.Revision;
import ec.uio.reports.domain.Report;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.Note;
import ec.uio.reports.domain.Report.PrivateResourceNotFound;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** All externally reachable reads revalidate the exact reportable snapshot. */
public final class ReportStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public ReportStore(JdbcTemplate db, TransactionTemplate transaction, Clock clock) {
        this.db = db;
        this.transaction = transaction;
        this.clock = clock;
    }

    public Revision create(Actor actor, StudySnapshot snapshot, Runnable refresh) {
        return locked(actor, snapshot, refresh, () -> {
            var study = snapshot.study();
            db.update("""
                    INSERT INTO reports.snapshot VALUES (?, ?, ?::jsonb)
                    ON CONFLICT (snapshot_id) DO NOTHING
                    """, study.cut().snapshotId(), study.id(), JSON.writeValueAsString(snapshot));
            verifySnapshot(snapshot);
            return insert(Report.compose(actor, study, snapshot));
        });
    }

    public Revision read(Actor actor, StudySnapshot snapshot, UUID id, long version) {
        if (version < 1) throw new PrivateResourceNotFound();
        return find(actor, snapshot, id, version);
    }

    /** Return the newest revision of the most recently created report on this exact cut. */
    public Revision last(Actor actor, StudySnapshot snapshot) {
        var study = snapshot.study();
        Report.requireOwner(actor, study, study);
        UUID id = db.queryForList("""
                SELECT report_id FROM reports.revision
                WHERE study_id = ? AND snapshot_id = ? AND version = 1
                ORDER BY created_order DESC LIMIT 1
                """, UUID.class, study.id(), study.cut().snapshotId()).stream().findFirst()
                .orElseThrow(PrivateResourceNotFound::new);
        return find(actor, snapshot, id, 0);
    }

    public Revision edit(Actor actor, StudySnapshot snapshot, UUID id, Expected expected, List<Note> notes,
                         Runnable refresh) {
        return locked(actor, snapshot, refresh, () -> {
            Revision latest = latest(actor, snapshot, id, expected);
            return insert(latest.content().edit(actor, snapshot.study(), notes));
        });
    }

    public Revision review(Actor actor, StudySnapshot snapshot, UUID id, Expected expected, boolean confirmed,
                           Runnable refresh) {
        return locked(actor, snapshot, refresh, () -> {
            Revision latest = latest(actor, snapshot, id, expected);
            if (!confirmed) throw new IllegalStateException("REVIEW_NOT_CONFIRMED");
            if (latest.review() != null) throw new IllegalStateException("ALREADY_REVIEWED");
            var approval = new Review(actor.accountId(), clock.instant(), expected);
            db.update("INSERT INTO reports.approval VALUES (?, ?::jsonb)", expected.revisionId(),
                    JSON.writeValueAsString(approval));
            return new Revision(latest.content(), latest.digest(), approval);
        });
    }

    private Revision locked(Actor actor, StudySnapshot snapshot, Runnable refresh, Supplier<Revision> action) {
        var study = snapshot.study();
        Report.requireOwner(actor, study, study);
        var cut = study.cut();
        return transaction.execute(status -> {
            db.execute("SET LOCAL lock_timeout = '4s'");
            String encoded = JSON.writeValueAsString(cut);
            db.update("INSERT INTO reports.study_guard VALUES (?, ?::jsonb) ON CONFLICT DO NOTHING", study.id(), encoded);
            var previous = JSON.readValue(db.queryForObject("""
                    SELECT latest_cut FROM reports.study_guard WHERE study_id = ? FOR UPDATE
                    """, String.class, study.id()), Cut.class);
            if (cut.cutoff().isAfter(clock.instant()) || (!cut.equals(previous) && !cut.supersedes(previous))) {
                throw new IllegalStateException("INVALID_OR_STALE_CUT");
            }
            if (!cut.equals(previous)) {
                db.update("UPDATE reports.study_guard SET latest_cut = ?::jsonb WHERE study_id = ?", encoded, study.id());
            }
            Revision result = action.get();
            refresh.run();
            return result;
        });
    }

    private Revision insert(Report report) {
        var draft = new Revision(report, ReportRevisions.digest(report), null);
        db.update("""
                INSERT INTO reports.revision (report_id, version, revision_id, study_id, snapshot_id, draft)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                """, report.reportId(),
                report.version(), report.revisionId(), report.study().id(), report.study().cut().snapshotId(),
                JSON.writeValueAsString(draft));
        return draft;
    }

    private void verifySnapshot(StudySnapshot snapshot) {
        String value = db.queryForObject("SELECT snapshot FROM reports.snapshot WHERE snapshot_id = ?",
                String.class, snapshot.study().cut().snapshotId());
        if (!snapshot.equals(JSON.readValue(value, StudySnapshot.class))) {
            throw new IllegalStateException("SNAPSHOT_CONFLICT");
        }
    }

    private Revision latest(Actor actor, StudySnapshot snapshot, UUID id, Expected expected) {
        Revision latest = find(actor, snapshot, id, 0);
        if (!latest.expected().equals(expected)) throw new IllegalStateException("STALE_REVISION");
        return latest;
    }

    private Revision find(Actor actor, StudySnapshot snapshot, UUID id, long version) {
        var current = snapshot.study();
        Revision row = db.query("""
                SELECT r.draft, a.approval FROM reports.revision r
                JOIN reports.study_guard g USING(study_id)
                LEFT JOIN reports.approval a USING(revision_id)
                WHERE r.study_id = ? AND report_id = ? AND (? = 0 OR version = ?)
                  AND g.latest_cut = ?::jsonb
                ORDER BY version DESC LIMIT 1
                """, (rs, index) -> {
                    var draft = JSON.readValue(rs.getString(1), Revision.class);
                    var reviewed = rs.getString(2);
                    return new Revision(draft.content(), draft.digest(),
                            reviewed == null ? null : JSON.readValue(reviewed, Review.class));
                }, current.id(), id, version, version, JSON.writeValueAsString(current.cut()))
                .stream().findFirst().orElseThrow(PrivateResourceNotFound::new);
        Report.requireCurrent(actor, current, row.content().study());
        verifySnapshot(snapshot);
        if (!row.digest().equals(ReportRevisions.digest(row.content()))
                || !id.equals(row.content().reportId())
                || (row.review() != null && (!row.expected().equals(row.review().approved())
                || !row.review().reviewerId().equals(actor.accountId())))) {
            throw new IllegalStateException("INVALID_REVISION");
        }
        return row;
    }
}
