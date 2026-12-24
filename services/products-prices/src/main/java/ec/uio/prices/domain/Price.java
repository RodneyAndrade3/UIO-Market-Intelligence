package ec.uio.prices.domain;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Immutable statement of a verified MS-04 observation. */
public record Price(UUID evidenceId, long evidenceVersion, UUID sourceId, long sourceVersion, long policyVersion,
                    String attribution, LocalDate observedOn, String method, UUID establishmentId, String product,
                    String category, String characteristics, String presentation, BigDecimal quantity, String unit,
                    String currency, BigDecimal amount, String unknownReason, boolean promotion, String taxStatus) {
    public Price {
        if (evidenceId == null || sourceId == null || establishmentId == null || observedOn == null
                || evidenceVersion < 1 || sourceVersion < 1 || policyVersion < sourceVersion
                || !Set.of("MANUAL", "CSV").contains(method)
                || !Set.of("INCLUDED", "EXCLUDED", "UNKNOWN").contains(taxStatus)) {
            throw invalid();
        }
        attribution = required(attribution);
        product = required(product);
        presentation = required(presentation);
        category = optional(category);
        characteristics = optional(characteristics);
        quantity = decimal(quantity, false);
        unit = Unit.parse(unit).name();
        currency = currencyCode(currency);
        unknownReason = optional(unknownReason);
        if ((amount == null) == (unknownReason == null)) throw invalid();
        if (amount != null) amount = decimal(amount, true);
    }

    public UUID productId(UUID study) {
        // Presentation belongs to a price, allowing e.g. 500 g and 1 kg packs to be compared.
        var key = String.join("\0", study.toString(), product, category == null ? "" : category,
                characteristics == null ? "" : characteristics);
        return UUID.nameUUIDFromBytes(key.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    public boolean stale(LocalDate today) {
        return !today.isBefore(observedOn.plusDays(30));
    }

    public static String currencyCode(String input) {
        return Currency.getInstance(required(input).toUpperCase(Locale.ROOT)).getCurrencyCode();
    }

    private static String optional(String value) {
        return value == null || value.isBlank() ? null : required(value);
    }

    private static String required(String value) {
        if (value == null || value.isBlank() || value.length() > 1024 || value.indexOf(0) >= 0) throw invalid();
        return value.strip();
    }

    private static BigDecimal decimal(BigDecimal value, boolean zeroAllowed) {
        if (value == null || value.signum() < (zeroAllowed ? 0 : 1)
                || value.scale() > 6 || (long) value.precision() - value.scale() > 12) throw invalid();
        return value.stripTrailingZeros();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("INVALID_PRICE_FIELDS");
    }
}
