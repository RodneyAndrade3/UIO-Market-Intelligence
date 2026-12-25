package ec.uio.suppliers;

import ec.uio.suppliers.domain.Catalog;
import ec.uio.suppliers.domain.Catalog.Entry;
import ec.uio.suppliers.domain.Offer;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CatalogTest {
    private static final LocalDate TODAY = LocalDate.parse("2026-12-12");

    @Test
    void keepsZeroButExcludesUnknownExpiredUndatedAndNinetyDayOldObservations() {
        var zero = offer("0", TODAY.minusDays(89), TODAY, null, "kg", "USD", "pickup");
        var known = offer("12", TODAY, TODAY, null, "kg", "USD", "pickup");
        var unknown = offer(null, TODAY, null, null, "kg", "USD", "pickup");
        var expired = offer("30", TODAY.minusDays(1), TODAY.minusDays(1), null, "kg", "USD", "pickup");
        var overdue = offer("50", TODAY.minusDays(90), TODAY, null, "kg", "USD", "pickup");
        var undated = offer("80", TODAY, null, null, "kg", "USD", "pickup");
        var rows = List.of(zero, known, unknown, expired, overdue, undated).stream()
                .map(value -> new Entry(randomUUID(), value)).toList();
        assertThat(zero.verification(TODAY)).isEqualTo(Offer.Verification.VERIFIED);
        assertThat(overdue.verification(TODAY)).isEqualTo(Offer.Verification.REVIEW_DUE);
        assertThat(unknown.kind()).isEqualTo(Offer.Kind.QUOTE_NEEDED);
        assertThat(unknown.amount()).isNull();
        assertThat(zero.kind()).isEqualTo(Offer.Kind.PUBLISHED_OFFER);
        var page = Catalog.list(rows, "  Coffee  beans ", 1, 0, TODAY);
        assertThat(page.total()).isEqualTo(6);
        assertThat(page.suppliers()).hasSize(1);
        assertThat(page.comparisons()).singleElement().satisfies(group -> {
            assertThat(group.count()).isEqualTo(2);
            assertThat(group.average()).isEqualByComparingTo("6");
        });
        assertThat(Catalog.list(rows, "tea", 50, 0, TODAY).total()).isZero();
    }

    @Test
    void neverMixesCurrencyUnitDeliveryOrExplicitConfirmationAndCountsOneOfferPerBusiness() {
        UUID business = randomUUID();
        var quote = offer("5", TODAY, TODAY, "quote:" + randomUUID(), "kg", "USD", "pickup");
        assertThat(quote.kind()).isEqualTo(Offer.Kind.CONFIRMED_QUOTE);
        var rows = List.of(new Entry(business, offer("1", TODAY.minusDays(1), TODAY, null, "kg", "USD", "pickup")),
                new Entry(business, offer("3", TODAY, TODAY, null, "kg", "USD", "pickup")),
                new Entry(business, quote),
                new Entry(randomUUID(), offer("7", TODAY, TODAY, null, "lb", "USD", "pickup")),
                new Entry(randomUUID(), offer("9", TODAY, TODAY, null, "kg", "EUR", "pickup")),
                new Entry(randomUUID(), offer("11", TODAY, TODAY, null, "kg", "USD", "delivery")));
        var page = Catalog.list(rows, "", 50, 0, TODAY);
        assertThat(page.total()).isEqualTo(4);
        assertThat(page.comparisons()).hasSize(5).allMatch(group -> group.count() == 1)
                .noneMatch(group -> group.average().compareTo(BigDecimal.ONE) == 0);
    }

    @Test
    void conflictingSameDayObservationsRemainVisibleWithoutAnArbitraryAverage() {
        var business = randomUUID();
        var rows = List.of(new Entry(business, offer("1", TODAY, TODAY, null, "kg", "USD", "pickup")),
                new Entry(business, offer("3", TODAY, TODAY, null, "kg", "USD", "pickup")));
        var page = Catalog.list(rows, "", 50, 0, TODAY);
        assertThat(page.suppliers().getFirst().quotes()).hasSize(2);
        assertThat(page.comparisons()).isEmpty();
    }

    @Test
    void rejectsUnsafeReferencesMissingConfirmationTermsAndInvalidPagination() {
        assertThatThrownBy(() -> offer("1", TODAY, TODAY, "raw@example.invalid", "kg", "USD", "pickup"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offer("1", TODAY, null, "quote:" + randomUUID(), "kg", "USD", "pickup"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Catalog.list(List.of(), "", 51, 0, TODAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Catalog.list(List.of(), "", 1, -1, TODAY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void newerExpiredObservationSupersedesAnOlderValidOfferEvenAcrossPages() {
        var supplier = randomUUID();
        var older = offer("2", TODAY.minusDays(3), TODAY.plusDays(5), null, "kg", "USD", "pickup");
        var expired = offer("4", TODAY.minusDays(2), TODAY.minusDays(1), null, "kg", "USD", "pickup");
        var valid = offer("9", TODAY, TODAY, null, "kg", "USD", "pickup");
        var entries = List.of(new Entry(supplier, older), new Entry(randomUUID(), valid), new Entry(supplier, expired));

        var first = Catalog.list(entries, "", 1, 0, TODAY);
        var second = Catalog.list(entries, "", 1, 1, TODAY);
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.suppliers().getFirst().supplierId()).isNotEqualTo(second.suppliers().getFirst().supplierId());
        assertThat(first.comparisons()).isEqualTo(second.comparisons()).singleElement().satisfies(group -> {
            assertThat(group.count()).isOne();
            assertThat(group.average()).isEqualByComparingTo("9");
        });
    }

    @Test
    void rejectsInvalidAmountsAndConflictingValidityDoesNotAffectTheAverage() {
        assertThatThrownBy(() -> offer("-1", TODAY, TODAY, null, "kg", "USD", "pickup"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offer("1.0000001", TODAY, TODAY, null, "kg", "USD", "pickup"))
                .isInstanceOf(IllegalArgumentException.class);
        var id = randomUUID();
        var entries = List.of(new Entry(id, offer("5", TODAY, TODAY, null, "kg", "USD", "pickup")),
                new Entry(id, offer("5", TODAY, TODAY.plusDays(1), null, "kg", "USD", "pickup")),
                new Entry(randomUUID(), offer("7", TODAY, TODAY, null, "kg", "USD", "pickup")));
        assertThat(Catalog.list(entries, "", 20, 0, TODAY).comparisons()).singleElement().satisfies(group -> {
            assertThat(group.count()).isOne();
            assertThat(group.average()).isEqualByComparingTo("7");
        });
    }

    private static Offer offer(String amount, LocalDate date, LocalDate validity, String confirmation, String unit,
                               String currency, String delivery) {
        return new Offer(randomUUID(), 2, randomUUID(), 1, 1, "Owner", date, "Supplier", "Quito", "coffee beans",
                "Quito", "contact:" + randomUUID(), unit, BigDecimal.ONE, currency,
                amount == null ? null : new BigDecimal(amount), amount == null ? "Request quote" : null,
                validity, delivery, "cash", confirmation);
    }
}
