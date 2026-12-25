package ec.uio.suppliers.domain;

import ec.uio.suppliers.domain.Offer.Terms;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class Catalog {
    public static final int MAX_SUPPLIERS = 100;
    public static final int MAX_PAGE = 50;

    private Catalog() { }

    public record Entry(UUID supplierId, Offer offer) { }
    public record Supplier(UUID supplierId, String name, String location, List<Offer> quotes) { }
    public record Comparison(Terms terms, int count, BigDecimal average) { }
    public record Page(int total, int limit, int offset, List<Supplier> suppliers, List<Comparison> comparisons) { }

    public static Page list(List<Entry> current, String input, int limit, int offset, LocalDate today) {
        if (limit < 1 || limit > MAX_PAGE || offset < 0 || input.length() > 1024 || input.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid supplier filter");
        }
        String filter = Offer.normalize(input);
        var groups = new LinkedHashMap<UUID, List<Offer>>();
        for (Entry row : current) {
            if (filter.isEmpty() || Offer.normalize(row.offer.input()).equals(filter)) {
                groups.computeIfAbsent(row.supplierId, ignored -> new ArrayList<>()).add(row.offer);
            }
        }
        var suppliers = groups.entrySet().stream().map(group -> supplier(group.getKey(), group.getValue()))
                .sorted(Comparator.comparing(Supplier::name).thenComparing(Supplier::supplierId)).toList();
        return new Page(suppliers.size(), limit, offset, suppliers.stream().skip(offset).limit(limit).toList(),
                compare(suppliers, today));
    }

    public static Supplier supplier(UUID id, List<Offer> offers) {
        var sorted = offers.stream().sorted(Comparator.comparing(Offer::observedOn).reversed()
                .thenComparing(Offer::evidenceId)).toList();
        return new Supplier(id, sorted.getFirst().name(), sorted.getFirst().location(), sorted);
    }

    private static List<Comparison> compare(List<Supplier> suppliers, LocalDate today) {
        var samples = new LinkedHashMap<Terms, List<BigDecimal>>();
        for (Supplier supplier : suppliers) {
            // A frequent contributor gets one vote per set of terms. A newer expired
            // quote supersedes the older one even if its validity ended sooner.
            var latest = new LinkedHashMap<Terms, Offer>();
            var ambiguous = new HashSet<Terms>();
            for (Offer quote : supplier.quotes) {
                Terms terms = quote.terms();
                Offer previous = latest.putIfAbsent(terms, quote);
                if (previous != null && previous.observedOn().equals(quote.observedOn())
                        && (!Objects.equals(previous.amount(), quote.amount())
                        || !Objects.equals(previous.validThrough(), quote.validThrough()))) {
                    ambiguous.add(terms);
                }
            }
            latest.forEach((terms, offer) -> {
                if (!ambiguous.contains(terms) && offer.comparable(today)) {
                    samples.computeIfAbsent(terms, ignored -> new ArrayList<>()).add(offer.amount());
                }
            });
        }
        return samples.entrySet().stream().map(group -> {
            var amounts = group.getValue();
            var total = amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            return new Comparison(group.getKey(), amounts.size(),
                    total.divide(BigDecimal.valueOf(amounts.size()), 6, RoundingMode.HALF_UP));
        }).toList();
    }
}
