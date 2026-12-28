package ec.uio.analysis.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Trusted projection. All observations must already be scoped and authorized for owner display. */
public record StudyCut(Key key, Context context, List<Observation> observations) {
    public enum Topic { CUSTOMERS, COMPETITION, PRODUCTS, PRICES, SUPPLIERS }
    public enum Coverage { COMPLETE, PARTIAL, UNKNOWN, SYNTHETIC }

    public record Key(UUID studyId, long studyVersion, long evidenceVersion) {
        public Key {
            Objects.requireNonNull(studyId);
            if (studyVersion < 1 || evidenceVersion < 0) throw new IllegalArgumentException("INVALID_VERSION");
        }

        public boolean precedesOrEquals(Key next) {
            return studyId.equals(next.studyId) && studyVersion <= next.studyVersion
                    && evidenceVersion <= next.evidenceVersion;
        }
    }

    /** Focus is an optional explicit objective category, never inferred from keywords. */
    public record Context(String objective, Topic focus, String activity, String area, Coverage coverage) {
        public Context {
            objective = required(objective);
            activity = required(activity);
            area = required(area);
            Objects.requireNonNull(coverage);
        }

        /** Coverage follows the evidence version, while the geographic area belongs to the study. */
        public boolean sameStudyDefinition(Context other) {
            return objective.equals(other.objective) && focus == other.focus
                    && activity.equals(other.activity) && area.equals(other.area);
        }
    }

    public record Reference(UUID id, long version) {
        public Reference {
            Objects.requireNonNull(id);
            if (version < 1) throw new IllegalArgumentException("INVALID_REFERENCE");
        }
    }

    /** Comparison groups are normalized upstream. Zero is a known observation. */
    public record Price(UUID establishment, String comparisonGroup, BigDecimal amount, String unknownReason) {
        public Price {
            Objects.requireNonNull(establishment);
            comparisonGroup = required(comparisonGroup);
            if (amount == null) {
                unknownReason = required(unknownReason);
            } else if (amount.signum() < 0 || unknownReason != null) {
                throw new IllegalArgumentException("INVALID_PRICE");
            }
        }
    }

    public record Observation(UUID studyId, Reference evidence, Reference source, LocalDate observedOn,
                              String sourceRights, Topic topic, boolean accepted, boolean conflicting,
                              Price price, String limitation) {
        public Observation {
            Objects.requireNonNull(studyId);
            Objects.requireNonNull(evidence);
            Objects.requireNonNull(source);
            Objects.requireNonNull(observedOn);
            sourceRights = required(sourceRights);
            Objects.requireNonNull(topic);
            if ((topic == Topic.PRICES) != (price != null)) throw new IllegalArgumentException("INVALID_PRICE_TOPIC");
            if (limitation != null || topic == Topic.CUSTOMERS) limitation = required(limitation);
        }
    }

    public StudyCut {
        Objects.requireNonNull(key);
        Objects.requireNonNull(context);
        if (observations.stream().anyMatch(row -> !key.studyId().equals(row.studyId()))) {
            throw new IllegalArgumentException("MIXED_STUDIES");
        }
        observations = observations.stream().filter(Observation::accepted)
                .sorted(Comparator.comparing(row -> row.evidence().id())).toList();
        if (observations.stream().map(row -> row.evidence().id()).distinct().count() != observations.size()) {
            throw new IllegalArgumentException("DUPLICATE_EVIDENCE");
        }
    }

    static String required(String value) {
        if (value == null || value.isBlank() || value.length() > 2000) {
            throw new IllegalArgumentException("INVALID_TEXT");
        }
        return value.strip();
    }
}
