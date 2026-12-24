package ec.uio.prices.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

public final class Analysis {
    private Analysis() { }

    public record Page(int page, int size) {
        public Page {
            if (page < 0 || size < 1 || size > 50) throw new IllegalArgumentException("INVALID_PAGE");
        }

        public <T> List<T> slice(List<T> rows) {
            int start = (int) Math.min(rows.size(), (long) page * size);
            return List.copyOf(rows.subList(start, Math.min(start + size, rows.size())));
        }
    }

    public record Item(UUID priceId, long revision, BigDecimal normalizedAmount, String exclusion) { }

    public record Comparison(UUID studyId, UUID productId, LocalDate asOf, String unit, String currency,
                             int page, int size, int total, String status, int n, BigDecimal min, BigDecimal max,
                             BigDecimal mean, BigDecimal median, Map<String, Integer> exclusions, List<Item> items) { }

    /** All current revisions of a single product, ordered by price ID. Pagination never changes statistics. */
    public static Comparison compare(UUID studyId, List<Revision> rows, LocalDate today, Set<UUID> active,
                                     String requestedCurrency, String requestedUnit, Page page) {
        var base = Unit.parse(rows.getFirst().price().unit()).base();
        var unit = requestedUnit.isBlank() ? base : Unit.parse(requestedUnit);
        if (unit.base() != base) throw new IllegalArgumentException("INCOMPATIBLE_UNIT");
        String currency = requestedCurrency.isBlank() ? "USD" : Price.currencyCode(requestedCurrency);
        var amounts = new ArrayList<BigDecimal>();
        var reasons = new TreeMap<String, Integer>();
        var items = new ArrayList<Item>();
        for (var row : rows) {
            var price = row.price();
            String exclusion = exclusion(price, today, active, currency);
            BigDecimal normalized = null;
            if (exclusion == null) {
                normalized = unit.normalize(price);
                amounts.add(normalized);
            } else {
                reasons.merge(exclusion, 1, Integer::sum);
            }
            items.add(new Item(row.priceId(), row.revision(), normalized, exclusion));
        }
        amounts.sort(BigDecimal::compareTo);
        int n = amounts.size();
        BigDecimal sum = amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Comparison(studyId, rows.getFirst().productId(), today, unit.name(), currency,
                page.page(), page.size(), rows.size(), n < 2 ? "INSUFFICIENT_DATA" : "OK", n,
                n == 0 ? null : amounts.getFirst(), n == 0 ? null : amounts.getLast(),
                n == 0 ? null : sum.divide(BigDecimal.valueOf(n), 24, RoundingMode.HALF_EVEN).stripTrailingZeros(),
                n == 0 ? null : amounts.get((n - 1) / 2).add(amounts.get(n / 2)).divide(BigDecimal.TWO).stripTrailingZeros(),
                reasons, page.slice(items));
    }

    private static String exclusion(Price price, LocalDate today, Set<UUID> active, String currency) {
        if (!active.contains(price.establishmentId())) return "INACTIVE_ESTABLISHMENT";
        if (price.stale(today)) return "STALE";
        if (price.amount() == null) return "UNKNOWN_AMOUNT";
        if (!currency.equals(price.currency())) return "CURRENCY_MISMATCH";
        if (price.promotion()) return "PROMOTION";
        if (!"INCLUDED".equals(price.taxStatus())) return "TAX_NOT_INCLUDED_OR_UNKNOWN";
        return null;
    }
}
