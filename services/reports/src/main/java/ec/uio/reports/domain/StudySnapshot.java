package ec.uio.reports.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** An authorized cut supplied by the analysis service, with reportable sources only. */
public record StudySnapshot(Study study, String geographicCoverage, List<String> limitations,
                            Map<Topic, List<Finding>> findings) {

    public record Study(UUID id, UUID ownerAccountId, Cut cut) {
        public Study {
            Objects.requireNonNull(id);
            Objects.requireNonNull(ownerAccountId);
            Objects.requireNonNull(cut);
        }
    }

    public record Cut(UUID snapshotId, long studyVersion, long evidenceVersion, Instant cutoff) {
        public Cut {
            Objects.requireNonNull(snapshotId);
            Objects.requireNonNull(cutoff);
            if (studyVersion < 1 || evidenceVersion < 0) throw new IllegalArgumentException("INVALID_VERSION");
        }

        /** A distinct cut must advance at least one coordinate and roll none back. */
        public boolean supersedes(Cut older) {
            return !snapshotId.equals(older.snapshotId) && studyVersion >= older.studyVersion
                    && evidenceVersion >= older.evidenceVersion && !cutoff.isBefore(older.cutoff)
                    && (studyVersion > older.studyVersion || evidenceVersion > older.evidenceVersion
                    || cutoff.isAfter(older.cutoff));
        }
    }

    public enum Topic {
        BUSINESS, GEOGRAPHY, COMPETITION, PRODUCTS, PRICES, SUPPLIERS, SURVEYS,
        OPPORTUNITIES, RISKS, GAPS, PRELIMINARY_CONCLUSIONS
    }

    public enum Kind {
        OBSERVATION, INTERPRETATION, AUDIENCE_HYPOTHESIS, SURVEY_RESULT, MISSING_COMMERCIAL_VALUE, CONFLICT
    }

    public record Source(String reference, String version, LocalDate observedOn, String rights) {
        public Source {
            reference = required(reference);
            version = required(version);
            Objects.requireNonNull(observedOn);
            rights = required(rights);
        }
    }

    /** Sample size describes actual responses for this result, never a target or forecast. */
    public record Sample(int size, String limitations) {
        public Sample {
            if (size < 1) throw new IllegalArgumentException("INVALID_SAMPLE");
            limitations = required(limitations);
        }
    }

    public record Finding(Kind kind, String text, Source source, Sample sample) {
        public Finding {
            Objects.requireNonNull(kind);
            text = required(text);
            Objects.requireNonNull(source);
            if ((kind == Kind.SURVEY_RESULT) != (sample != null)) {
                throw new IllegalArgumentException("INVALID_SURVEY_RESULT");
            }
        }
    }

    public StudySnapshot {
        Objects.requireNonNull(study);
        geographicCoverage = required(geographicCoverage);
        limitations = limitations.stream().map(StudySnapshot::required).toList();
        LocalDate cutoff = study.cut().cutoff().atZone(ZoneOffset.UTC).toLocalDate();
        var copy = new EnumMap<Topic, List<Finding>>(Topic.class);
        findings.forEach((topic, entries) -> {
            var items = List.copyOf(entries);
            for (Finding item : items) {
                if (item.source().observedOn().isAfter(cutoff)) {
                    throw new IllegalArgumentException("SOURCE_AFTER_CUTOFF");
                }
                if ((topic == Topic.SURVEYS) != (item.kind() == Kind.SURVEY_RESULT)) {
                    throw new IllegalArgumentException("INVALID_SURVEY_SECTION");
                }
            }
            copy.put(topic, items);
        });
        findings = Map.copyOf(copy);
    }

    static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("MISSING_TEXT");
        return value;
    }
}
