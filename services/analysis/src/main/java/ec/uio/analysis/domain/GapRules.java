package ec.uio.analysis.domain;

import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Coverage;
import ec.uio.analysis.domain.StudyCut.Observation;
import ec.uio.analysis.domain.StudyCut.Reference;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/** Presence checks only. An observed topic never implies a representative market sample. */
public final class GapRules {
    private GapRules() {}

    public enum Priority { HIGH, MEDIUM }
    public record Gap(Topic topic, Priority priority, String reason, String consequence, String suggestedSource,
                      String action, List<String> audienceHypotheses, List<Reference> relatedEvidence) {
        public Gap {
            audienceHypotheses = List.copyOf(audienceHypotheses);
            relatedEvidence = List.copyOf(relatedEvidence);
        }
    }

    public static List<Gap> diagnose(StudyCut cut) {
        return Arrays.stream(Topic.values())
                .map(topic -> assess(cut, topic))
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(Gap::priority).thenComparing(Gap::topic))
                .toList();
    }

    private static Gap assess(StudyCut cut, Topic topic) {
        Context context = cut.context();
        List<Observation> rows = cut.observations().stream().filter(row -> row.topic() == topic).toList();
        boolean limitedArea = topic == Topic.COMPETITION && context.coverage() != Coverage.COMPLETE;
        String reason;
        if (rows.stream().anyMatch(Observation::conflicting)) {
            reason = "Accepted observations conflict. Verify them against the original sources.";
        } else if (rows.isEmpty()) {
            reason = "No accepted observations for this topic.";
        } else if (topic == Topic.PRICES && !comparable(rows)) {
            reason = "No pair of known prices from distinct establishments in one comparison group.";
        } else if (limitedArea) {
            reason = "Geographic coverage is " + context.coverage() + " in " + context.area() + ".";
        } else {
            return null;
        }

        Priority priority = topic == context.focus() || topic == Topic.CUSTOMERS || limitedArea
                ? Priority.HIGH : Priority.MEDIUM;
        List<Reference> references = rows.stream().map(Observation::evidence).toList();
        return switch (topic) {
            case CUSTOMERS -> new Gap(topic, priority, reason,
                    "Nearby places cannot establish who lives here or who would buy.",
                    "Consenting participants in " + context.area(),
                    "Propose a survey on purchase frequency and preferences. Confirm audiences before recruitment.",
                    context.activity().equals("cafeteria")
                            ? List.of("Local residents", "Local workers", "Coffee shop consumers")
                            : List.of("Potential customers of " + context.activity()), references);
            case COMPETITION -> new Gap(topic, priority, reason,
                    "The set of competitors may be incomplete.", "Permitted directories and field visits",
                    "Verify competing " + context.activity() + " establishments in " + context.area() + ".",
                    List.of(), references);
            case PRODUCTS -> new Gap(topic, priority, reason,
                    "It is unclear which offers can be compared.", "Dated menus and product catalogues",
                    "Record products with their presentation, quantity and unit.", List.of(), references);
            case PRICES -> new Gap(topic, priority, reason,
                    "A local price comparison would be unreliable.", "Dated price lists from distinct establishments",
                    "Collect comparable amounts with units, currency, taxes and promotion status.", List.of(), references);
            case SUPPLIERS -> new Gap(topic, priority, reason,
                    "Supply feasibility is uncertain.", "Suppliers serving " + context.area(),
                    "Request quotes with validity, minimum order and delivery terms.", List.of(), references);
        };
    }

    private static boolean comparable(List<Observation> rows) {
        return rows.stream().map(Observation::price).filter(price -> price.amount() != null)
                .collect(Collectors.groupingBy(StudyCut.Price::comparisonGroup,
                        Collectors.mapping(StudyCut.Price::establishment, Collectors.toSet())))
                .values().stream().anyMatch(establishments -> establishments.size() >= 2);
    }
}
