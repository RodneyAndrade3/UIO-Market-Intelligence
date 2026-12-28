package ec.uio.analysis.adapters.out;

import ec.uio.analysis.application.GapAssessments.PrivateResourceNotFound;
import ec.uio.analysis.domain.GapAssessment;
import ec.uio.analysis.domain.GapAssessment.Decision;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Serialize mutations across instances. Recheck owner scope and rights before commit. */
public final class AnalysisJournal {
    /** Supplied by the trusted adapter. Every successful operation requires a final check inside its transaction. */
    public record Authorization(UUID id, UUID owner, long version, String activity, boolean synthetic,
                                boolean write, Consumer<StudyCut> recheck) {
        public Authorization {
            Objects.requireNonNull(id);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(activity);
            Objects.requireNonNull(recheck);
        }
    }

    public record Entry(UUID snapshotId, Instant cutoff, GapAssessment plan) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public AnalysisJournal(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
    }

    public Entry assess(Authorization auth, StudyCut cut) {
        if (!auth.id().equals(cut.key().studyId())) throw new PrivateResourceNotFound();
        if (!auth.write() || cut.key().studyVersion() != auth.version()) throw new IllegalStateException("STALE_CUT");
        if (cut.observations().size() > 1000 || !auth.activity().equals(cut.context().activity())
                || (auth.synthetic() && cut.context().coverage() != StudyCut.Coverage.SYNTHETIC)
                || cut.observations().stream().anyMatch(row -> row.observedOn()
                        .isAfter(clock.instant().atZone(ZoneOffset.UTC).toLocalDate()))) {
            throw new IllegalArgumentException("INVALID_CUT");
        }
        return locked(auth, () -> {
            var previous = lookup(auth, null);
            if (previous.isPresent()) {
                var entry = previous.get();
                var prior = entry.plan().cut();
                if (!prior.key().precedesOrEquals(cut.key())) throw new IllegalStateException("STALE_CUT");
                boolean studyReused = prior.key().studyVersion() == cut.key().studyVersion()
                        && !prior.context().sameStudyDefinition(cut.context());
                boolean evidenceReused = prior.key().evidenceVersion() == cut.key().evidenceVersion()
                        && (prior.context().coverage() != cut.context().coverage()
                        || !prior.observations().equals(cut.observations()));
                if (studyReused || evidenceReused) throw new IllegalStateException("VERSION_REUSED");
                if (prior.key().equals(cut.key())) return entry;
                append(auth, entry.plan().supersede());
            }
            return append(auth, GapAssessment.propose(cut));
        });
    }

    public Entry decide(Authorization auth, Key key, long revision, Topic topic, Decision decision) {
        if (!auth.write() || !auth.owner().equals(decision.owner())) throw new PrivateResourceNotFound();
        return locked(auth, () -> {
            var latest = lookup(auth, null).orElseThrow(PrivateResourceNotFound::new).plan();
            if (!latest.cut().key().equals(key) || auth.version() != key.studyVersion()) {
                throw new IllegalStateException("STALE_CUT");
            }
            return append(auth, latest.decide(revision, topic, decision));
        });
    }

    public Entry read(Authorization auth, Key requested) {
        return locked(auth, () -> {
            var entry = lookup(auth, requested).orElseThrow(PrivateResourceNotFound::new);
            if (entry.plan().cut().key().studyVersion() != auth.version()) {
                throw new IllegalStateException("STALE_CUT");
            }
            return entry;
        });
    }

    private Entry locked(Authorization auth, Supplier<Entry> operation) {
        return tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            if (auth.write()) {
                jdbc.update("INSERT INTO analysis.study_lock VALUES (?, ?) ON CONFLICT DO NOTHING", auth.id(), auth.owner());
            }
            String lock = auth.write() ? " FOR UPDATE" : " FOR SHARE";
            var owners = jdbc.queryForList("SELECT owner_id FROM analysis.study_lock WHERE study_id = ?" + lock,
                    UUID.class, auth.id());
            if (!owners.contains(auth.owner())) throw new PrivateResourceNotFound();
            var result = operation.get();
            auth.recheck().accept(result.plan().cut());
            return result;
        });
    }

    private Optional<Entry> lookup(Authorization auth, Key key) {
        if (key != null && !auth.id().equals(key.studyId())) throw new PrivateResourceNotFound();
        String filter = key == null ? "" : " AND study_version = ? AND evidence_version = ?";
        Object[] params = key == null ? new Object[]{auth.id(), auth.owner()}
                : new Object[]{auth.id(), auth.owner(), key.studyVersion(), key.evidenceVersion()};
        return jdbc.query("SELECT snapshot_id, cutoff, body FROM analysis.plan WHERE study_id = ? AND owner_id = ?"
                + filter + " ORDER BY study_version DESC, evidence_version DESC, revision DESC LIMIT 1",
                (rs, index) -> new Entry(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(),
                        mapper.readValue(rs.getString(3), GapAssessment.class)), params).stream().findFirst();
    }

    private Entry append(Authorization auth, GapAssessment plan) {
        var key = plan.cut().key();
        UUID snapshot = UUID.randomUUID();
        String json = mapper.writeValueAsString(plan);
        if (json.length() > 500_000) throw new IllegalStateException("PLAN_SIZE_LIMIT");
        var cutoff = jdbc.queryForObject("""
                INSERT INTO analysis.plan(study_id, owner_id, study_version, evidence_version,
                                            revision, snapshot_id, cutoff, body)
                VALUES (?, ?, ?, ?, ?, ?, GREATEST(?, (SELECT cutoff + interval '1 microsecond' FROM analysis.plan
                  WHERE study_id = ? ORDER BY study_version DESC, evidence_version DESC, revision DESC LIMIT 1)),
                  CAST(? AS jsonb))
                RETURNING cutoff
                """, java.sql.Timestamp.class, auth.id(), auth.owner(), key.studyVersion(), key.evidenceVersion(),
                plan.revision(), snapshot, java.sql.Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)),
                auth.id(), json);
        return new Entry(snapshot, cutoff.toInstant(), plan);
    }
}
