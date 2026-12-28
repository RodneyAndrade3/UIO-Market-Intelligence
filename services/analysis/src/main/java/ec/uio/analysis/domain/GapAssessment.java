package ec.uio.analysis.domain;

import ec.uio.analysis.domain.GapRules.Gap;
import ec.uio.analysis.domain.StudyCut.Reference;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Immutable per-cut plan. The original gap and every owner decision survive edits and supersession. */
public record GapAssessment(StudyCut cut, long revision, boolean superseded, List<Recommendation> recommendations) {
    public enum State { PROPOSED, ACCEPTED, DISMISSED, IN_PROGRESS, COMPLETED, SUPERSEDED }

    public record Decision(UUID owner, Instant at, State state, String action, Reference evidence, String outcome) {
        public Decision {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(at);
            Objects.requireNonNull(state);
        }
    }

    public record Recommendation(Gap gap, String action, State state, List<Decision> decisions) {
        public Recommendation {
            decisions = List.copyOf(decisions);
        }

        private Recommendation supersede() {
            return switch (state) {
                case COMPLETED, DISMISSED, SUPERSEDED -> this;
                default -> new Recommendation(gap, action, State.SUPERSEDED, decisions);
            };
        }
    }

    public GapAssessment {
        recommendations = List.copyOf(recommendations);
    }

    public static GapAssessment propose(StudyCut cut) {
        return new GapAssessment(cut, 1, false, GapRules.diagnose(cut).stream()
                .map(gap -> new Recommendation(gap, gap.action(), State.PROPOSED, List.of())).toList());
    }

    public GapAssessment supersede() {
        if (superseded) return this;
        return new GapAssessment(cut, Math.incrementExact(revision), true,
                recommendations.stream().map(Recommendation::supersede).toList());
    }

    public GapAssessment decide(long expectedRevision, Topic topic, Decision decision) {
        if (superseded || revision != expectedRevision) throw new IllegalStateException("STALE_ASSESSMENT");
        var revised = new ArrayList<>(recommendations);
        Recommendation current = recommendations.stream().filter(r -> r.gap().topic() == topic).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("NO_SUCH_GAP"));
        boolean valid = switch (current.state()) {
            case PROPOSED -> decision.state() == State.PROPOSED || decision.state() == State.ACCEPTED
                    || decision.state() == State.DISMISSED;
            case ACCEPTED -> decision.state() == State.IN_PROGRESS;
            case IN_PROGRESS -> decision.state() == State.COMPLETED;
            default -> false;
        };
        if (!valid) throw new IllegalStateException("INVALID_TRANSITION");
        if (decision.state() == State.COMPLETED) {
            if (decision.evidence() == null && decision.outcome() == null) {
                throw new IllegalArgumentException("COMPLETION_REQUIRES_EVIDENCE_OR_OUTCOME");
            }
            if (decision.outcome() != null) StudyCut.required(decision.outcome());
            if (decision.evidence() != null && cut.observations().stream().noneMatch(row ->
                    row.evidence().equals(decision.evidence()) && row.topic() == topic
                            && !row.conflicting() && (row.price() == null || row.price().amount() != null))) {
                throw new IllegalArgumentException("INVALID_EVIDENCE_LINK");
            }
        } else if (decision.evidence() != null || decision.outcome() != null) {
            throw new IllegalArgumentException("UNEXPECTED_COMPLETION");
        }
        String action = decision.state() == State.PROPOSED ? StudyCut.required(decision.action()) : current.action();
        var decisions = new ArrayList<>(current.decisions());
        decisions.add(decision);
        revised.set(revised.indexOf(current), new Recommendation(current.gap(), action, decision.state(), decisions));
        return new GapAssessment(cut, Math.incrementExact(revision), false, revised);
    }
}
