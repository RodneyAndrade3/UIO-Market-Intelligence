package ec.uio.suppliers.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Locale;
import java.util.UUID;

public record Offer(UUID evidenceId, long evidenceVersion, UUID sourceId, long sourceVersion, long policyVersion,
                    String attribution, LocalDate observedOn, String name, String location, String input,
                    String coverage, String contactReference, String unit, BigDecimal minimumQuantity,
                    String currency, BigDecimal amount, String unknownReason, LocalDate validThrough,
                    String delivery, String conditions, String confirmationReference) {
    public enum Kind { QUOTE_NEEDED, PUBLISHED_OFFER, CONFIRMED_QUOTE }
    public enum Verification { VERIFIED, REVIEW_DUE }
    public record Business(String name, String location) { }
    public record Terms(String input, String coverage, Kind kind, String unit, BigDecimal minimumQuantity,
                        String currency, String delivery, String conditions) { }

    public Offer {
        if (evidenceId == null || sourceId == null || observedOn == null || evidenceVersion < 1
                || sourceVersion < 1 || policyVersion < sourceVersion) {
            throw new IllegalArgumentException("Invalid provenance");
        }
        name = required(name);
        location = required(location);
        input = required(input);
        coverage = required(coverage);
        unit = required(unit);
        attribution = required(attribution);
        currency = Currency.getInstance(required(currency)).getCurrencyCode();
        minimumQuantity = decimal(minimumQuantity, false);
        amount = amount == null ? null : decimal(amount, true);
        unknownReason = optional(unknownReason);
        delivery = optional(delivery);
        conditions = optional(conditions);
        contactReference = reference(contactReference, "contact:");
        confirmationReference = reference(confirmationReference, "quote:");
        if ((amount == null) != (unknownReason != null)
                || (validThrough != null && validThrough.isBefore(observedOn))
                || (confirmationReference != null && (amount == null || validThrough == null))) {
            throw new IllegalArgumentException("Invalid quote terms");
        }
    }

    public Business business() {
        return new Business(normalize(name), normalize(location));
    }

    public Terms terms() {
        return new Terms(normalize(input), coverage, kind(), unit, minimumQuantity, currency, delivery, conditions);
    }

    public Kind kind() {
        if (amount == null) return Kind.QUOTE_NEEDED;
        return confirmationReference == null ? Kind.PUBLISHED_OFFER : Kind.CONFIRMED_QUOTE;
    }

    public Verification verification(LocalDate today) {
        return today.isBefore(observedOn.plusDays(90)) ? Verification.VERIFIED : Verification.REVIEW_DUE;
    }

    public boolean expired(LocalDate today) {
        return validThrough != null && validThrough.isBefore(today);
    }

    public boolean comparable(LocalDate today) {
        return amount != null && validThrough != null && !expired(today) && verification(today) == Verification.VERIFIED;
    }

    public static String normalize(String value) {
        return value.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String reference(String value, String prefix) {
        String ref = optional(value);
        if (ref != null && (!ref.startsWith(prefix)
                || !ref.equals(prefix + UUID.fromString(ref.substring(prefix.length()))))) {
            throw new IllegalArgumentException("Invalid opaque reference");
        }
        return ref;
    }

    private static BigDecimal decimal(BigDecimal value, boolean allowZero) {
        if (value == null || value.signum() < (allowZero ? 0 : 1) || value.scale() > 6
                || (long) value.precision() - value.scale() > 12) {
            throw new IllegalArgumentException("Invalid decimal");
        }
        return value.stripTrailingZeros();
    }

    private static String required(String value) {
        if (optional(value) == null) throw new IllegalArgumentException("Required field");
        return value.strip();
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) return null;
        if (value.length() > 1024 || value.indexOf(0) >= 0) throw new IllegalArgumentException("Invalid text");
        return value.strip();
    }
}
