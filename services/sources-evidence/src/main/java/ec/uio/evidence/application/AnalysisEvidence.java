package ec.uio.evidence.application;

import ec.uio.evidence.application.EvidenceStore.Study;
import ec.uio.evidence.application.EvidenceStore.Study.Current;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue.Price;
import ec.uio.evidence.domain.Records.Use;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Minimal owner-display projection. A right to use a model is never inferred. */
public record AnalysisEvidence(long evidenceVersion, List<Observation> observations) {
    public record Reference(UUID id, int version) {}
    public record Quote(UUID establishment, String comparisonGroup, BigDecimal amount, String unknownReason) {}
    public record Observation(UUID studyId, Reference evidence, Reference source, LocalDate observedOn,
                              String sourceRights, String topic, boolean accepted, boolean conflicting,
                              Quote price, String limitation) {}
    private record PriceKey(UUID establishment, String group, LocalDate day) {}

    static AnalysisEvidence from(Study records, Clock clock) {
        var candidates = records.verifiedForAnalysis();
        if (candidates.size() > 1000) {
            throw new EvidenceProblem(EvidenceProblem.Kind.TOO_LARGE, "Analysis requires a complete bounded study");
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, clock.getZone());
        var rows = candidates.stream().filter(row -> usable(row, now, today)).toList();
        var amounts = new HashMap<PriceKey, BigDecimal>();
        var conflicts = new HashSet<PriceKey>();
        for (var row : rows) {
            Price price = row.evidence().value().price();
            if (price == null || price.amount() == null) continue;
            PriceKey key = key(price, row.evidence().observedOn());
            var previous = amounts.putIfAbsent(key, price.amount());
            if (previous != null && previous.compareTo(price.amount()) != 0) conflicts.add(key);
        }
        var observations = rows.stream().map(row -> {
            var item = row.evidence();
            var source = row.source();
            Price price = item.value().price();
            PriceKey key = price == null ? null : key(price, item.observedOn());
            var quote = price == null ? null : new Quote(price.establishmentId(), key.group(),
                    price.amount(), price.unknownReason());
            String topic = switch (item.value().type()) {
                case ESTABLISHMENT -> "COMPETITION";
                case PRICE -> "PRICES";
                case SUPPLIER -> "SUPPLIERS";
            };
            return new Observation(item.studyId(), new Reference(item.id(), item.version()),
                    new Reference(source.id(), source.version()), item.observedOn(), "OWNER_DISPLAY_ONLY",
                    topic, true, key != null && conflicts.contains(key), quote, null);
        }).toList();
        return new AnalysisEvidence(records.analysisVersion(rows), observations);
    }

    private static boolean usable(Current row, Instant now, LocalDate today) {
        var rights = row.source().rights();
        var offer = row.evidence().value().supplier();
        return rights.allows(Use.STORAGE, now) && rights.allows(Use.DISPLAY, now)
                && rights.allows(Use.REDISTRIBUTION, now) && !row.evidence().isStale(today)
                && (offer == null || offer.validThrough() == null || !offer.validThrough().isBefore(today));
    }

    private static PriceKey key(Price price, LocalDate day) {
        // Bound the comparison key without sharing product descriptions with other services.
        StringBuilder values = new StringBuilder();
        for (Object field : new Object[] {price.product(), price.presentation(), price.quantity(), price.unit(),
                price.currency(), price.promotion(), price.taxStatus(), price.category(), price.characteristics()}) {
            String text = field == null ? "" : field.toString().strip().toLowerCase(Locale.ROOT);
            values.append(text.length()).append(':').append(text);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(values.toString().getBytes(StandardCharsets.UTF_8));
            return new PriceKey(price.establishmentId(), HexFormat.of().formatHex(digest), day);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
