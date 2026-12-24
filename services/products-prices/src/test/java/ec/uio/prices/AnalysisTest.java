package ec.uio.prices;

import ec.uio.prices.domain.Analysis;
import ec.uio.prices.domain.Analysis.Page;
import ec.uio.prices.domain.Price;
import ec.uio.prices.domain.Revision;
import ec.uio.prices.domain.Unit;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnalysisTest {
    private final UUID study = randomUUID();
    private final UUID shop = randomUUID();
    private final LocalDate today = LocalDate.of(2026, 12, 6);

    @Test
    void normalizesCompatiblePacksBeforePagination() {
        var rows = List.of(row("1.00", "1", "kg", 0), row("1", "500", "g", 1), row("3", "1", "kg", 29));
        assertThat(rows).extracting(Revision::productId).containsOnly(rows.getFirst().productId());
        var summary = Analysis.compare(study, rows, today, Set.of(shop), "USD", "", new Page(1, 1));
        assertThat(summary.status()).isEqualTo("OK");
        assertThat(summary.n()).isEqualTo(3);
        assertThat(summary.unit()).isEqualTo("kg");
        assertThat(summary.min()).isEqualByComparingTo("1");
        assertThat(summary.max()).isEqualByComparingTo("3");
        assertThat(summary.mean()).isEqualByComparingTo("2");
        assertThat(summary.median()).isEqualByComparingTo("2");
        assertThat(summary.items()).singleElement().satisfies(item ->
                assertThat(item.normalizedAmount()).isEqualByComparingTo("2"));
        assertThatThrownBy(() -> Analysis.compare(study, rows, today, Set.of(shop), "USD", "l", new Page(0, 1)))
                .hasMessage("INCOMPATIBLE_UNIT");
        assertThat(Unit.l.normalize(row("1.50", "500", "ml", 0).price())).isEqualByComparingTo("3");
        assertThat(Unit.g.normalize(row("2", "1", "kg", 0).price())).isEqualByComparingTo("0.002");
    }

    @Test
    void unknownIsNeverFreeAndStaleStartsOnDayThirty() {
        var rows = List.of(row(null, "1", "kg", 1), row("2", "1", "kg", 30), row("0", "1", "kg", 29));
        var result = Analysis.compare(study, rows, today, Set.of(shop), "", "", new Page(0, 50));
        assertThat(result.exclusions()).isEqualTo(Map.of("UNKNOWN_AMOUNT", 1, "STALE", 1));
        assertThat(result.n()).isOne();
        assertThat(result.status()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(result.mean()).isEqualByComparingTo("0");
        var noSample = Analysis.compare(study, rows, today, Set.of(shop), "EUR", "", new Page(0, 2));
        assertThat(noSample.n()).isZero();
        assertThat(noSample.exclusions()).containsEntry("CURRENCY_MISMATCH", 1);
        assertThat(noSample.mean()).isNull();
        assertThat(noSample.median()).isNull();
        var inactive = Analysis.compare(study, rows, today, Set.of(), "", "", new Page(0, 2));
        assertThat(inactive.exclusions()).containsOnlyKeys("INACTIVE_ESTABLISHMENT");
    }

    @Test
    void evenMedianIsMeanOfCenterPairAndPagesHaveStrictBounds() {
        var rows = List.of(row("9", "1", "kg", 1), row("1", "1", "kg", 1),
                row("3", "1", "kg", 1), row("2", "1", "kg", 1));
        var result = Analysis.compare(study, rows, today, Set.of(shop), "", "", new Page(Integer.MAX_VALUE, 50));
        assertThat(result.items()).isEmpty();
        assertThat(result.median()).isEqualByComparingTo("2.5");
        assertThatThrownBy(() -> new Page(0, 51)).hasMessage("INVALID_PAGE");
        assertThatThrownBy(() -> new Page(-1, 1)).hasMessage("INVALID_PAGE");
        assertThatThrownBy(() -> new Page(0, 0)).hasMessage("INVALID_PAGE");
        assertThatThrownBy(() -> row("-1", "1", "kg", 1)).hasMessage("INVALID_PRICE_FIELDS");
        assertThatThrownBy(() -> row("1", "0", "kg", 1)).hasMessage("INVALID_PRICE_FIELDS");
        assertThatThrownBy(() -> row("0.0000001", "1", "kg", 1)).hasMessage("INVALID_PRICE_FIELDS");
    }

    private Revision row(String amount, String quantity, String unit, int daysAgo) {
        var price = new Price(randomUUID(), 2, randomUUID(), 1, 1, "Synthetic", today.minusDays(daysAgo),
                "MANUAL", shop, "Rice", "Grain", "Brown", "Bag of " + quantity + " " + unit, new BigDecimal(quantity),
                unit, "USD", amount == null ? null : new BigDecimal(amount), amount == null ? "Unavailable" : null,
                false, "INCLUDED");
        return new Revision(randomUUID(), price.productId(study), 1, randomUUID(), price);
    }
}
