package ec.uio.analysis.application;

import ec.uio.analysis.domain.GapAssessment;
import ec.uio.analysis.domain.GapAssessment.Decision;
import ec.uio.analysis.domain.GapAssessment.State;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Reference;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.io.Serial;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Single-process use cases. Supply a freshly authenticated actor and authoritative study on every call. */
public final class GapAssessments {
    public record Actor(UUID accountId, boolean active, boolean verified, boolean studyOwner) {}
    public record Study(UUID owner, Key current) {}

    public static final class PrivateResourceNotFound extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public PrivateResourceNotFound() { super("Resource not found"); }
    }

    private final Map<UUID, Study> observed = new HashMap<>();
    private final Map<Key, GapAssessment> history = new HashMap<>();
    private final Map<UUID, StudyCut> latest = new HashMap<>();
    private final Clock clock;

    public GapAssessments(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public synchronized GapAssessment assess(Actor actor, Study study, StudyCut cut) {
        authorize(actor, study, cut.key());
        if (!study.current().equals(cut.key())) throw new IllegalStateException("STALE_CUT");
        StudyCut prior = latest.get(cut.key().studyId());
        if (prior != null) {
            boolean studyReused = prior.key().studyVersion() == cut.key().studyVersion()
                    && !prior.context().sameStudyDefinition(cut.context());
            boolean evidenceReused = prior.key().evidenceVersion() == cut.key().evidenceVersion()
                    && (prior.context().coverage() != cut.context().coverage()
                        || !prior.observations().equals(cut.observations()));
            if (studyReused || evidenceReused) {
                throw new IllegalStateException("VERSION_REUSED");
            }
        }
        latest.put(cut.key().studyId(), cut);
        return history.computeIfAbsent(cut.key(), ignored -> GapAssessment.propose(cut));
    }

    public synchronized GapAssessment read(Actor actor, Study study, Key key) {
        authorize(actor, study, key);
        GapAssessment plan = history.get(key);
        if (plan == null) throw new PrivateResourceNotFound();
        return plan;
    }

    public GapAssessment edit(Actor actor, Study study, Key key, long revision, Topic topic, String action) {
        return decide(actor, study, key, revision, topic, State.PROPOSED, action, null, null);
    }

    public GapAssessment accept(Actor actor, Study study, Key key, long revision, Topic topic) {
        return decide(actor, study, key, revision, topic, State.ACCEPTED, null, null, null);
    }

    public GapAssessment dismiss(Actor actor, Study study, Key key, long revision, Topic topic) {
        return decide(actor, study, key, revision, topic, State.DISMISSED, null, null, null);
    }

    public GapAssessment start(Actor actor, Study study, Key key, long revision, Topic topic) {
        return decide(actor, study, key, revision, topic, State.IN_PROGRESS, null, null, null);
    }

    public GapAssessment complete(Actor actor, Study study, Key key, long revision, Topic topic,
                                  Reference evidence, String outcome) {
        return decide(actor, study, key, revision, topic, State.COMPLETED, null, evidence, outcome);
    }

    private synchronized GapAssessment decide(Actor actor, Study study, Key key, long revision, Topic topic,
                                              State state, String action, Reference evidence, String outcome) {
        GapAssessment plan = read(actor, study, key);
        if (!key.equals(study.current())) throw new IllegalStateException("STALE_CUT");
        Decision decision = new Decision(actor.accountId(), clock.instant(), state, action, evidence, outcome);
        GapAssessment next = plan.decide(revision, topic, decision);
        history.put(key, next);
        return next;
    }

    // Even a read of a newer authoritative version invalidates open work before regeneration.
    private void authorize(Actor actor, Study study, Key requested) {
        if (actor == null || actor.accountId() == null || !actor.active() || !actor.verified() || !actor.studyOwner()
                || study == null || !actor.accountId().equals(study.owner()) || study.current() == null
                || requested == null || !study.current().studyId().equals(requested.studyId())) {
            throw new PrivateResourceNotFound();
        }
        Study previous = observed.get(requested.studyId());
        if (previous != null) {
            if (!previous.owner().equals(study.owner())) throw new PrivateResourceNotFound();
            if (!previous.current().precedesOrEquals(study.current())) throw new IllegalStateException("STALE_CUT");
            if (!study.current().equals(previous.current())) {
                history.computeIfPresent(previous.current(), (ignored, plan) -> plan.supersede());
            }
        }
        observed.put(requested.studyId(), study);
    }
}
