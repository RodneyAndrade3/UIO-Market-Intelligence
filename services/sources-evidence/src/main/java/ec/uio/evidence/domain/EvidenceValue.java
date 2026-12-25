package ec.uio.evidence.domain;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Currency;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

import static ec.uio.evidence.domain.EvidenceProblem.invalid;

public record EvidenceValue(Establishment establishment, Price price, Supplier supplier) {
    public enum Type { ESTABLISHMENT, PRICE, SUPPLIER }

    public EvidenceValue {
        int count = (establishment == null ? 0 : 1) + (price == null ? 0 : 1) + (supplier == null ? 0 : 1);
        if (count != 1) {
            throw invalid("Exactly one typed value is required");
        }
    }

    public Type type() {
        if (establishment != null) {
            return Type.ESTABLISHMENT;
        }
        return price != null ? Type.PRICE : Type.SUPPLIER;
    }

    public String fingerprint(LocalDate observedOn) {
        String key = switch (type()) {
            case ESTABLISHMENT -> key(establishment.name.toLowerCase(Locale.ROOT),
                    establishment.address.toLowerCase(Locale.ROOT));
            case PRICE -> key(price.establishmentId, price.product, price.presentation, price.quantity, price.unit,
                    price.currency, price.amount, price.unknownReason, price.promotion, price.taxStatus, observedOn)
                    + (price.category == null && price.characteristics == null ? ""
                    : key(price.category, price.characteristics));
            case SUPPLIER -> key(supplier.name, supplier.input, supplier.location, supplier.coverage,
                    supplier.contactReference, supplier.unit, supplier.minimumQuantity, supplier.currency,
                    supplier.amount, supplier.unknownReason, supplier.validThrough, supplier.delivery,
                    supplier.conditions, observedOn)
                    + (supplier.confirmationReference == null ? "" : key(supplier.confirmationReference));
        };
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String key(Object... parts) {
        var result = new StringBuilder();
        for (Object part : parts) {
            String value = part == null ? "" : part.toString();
            result.append(value.length()).append(':').append(value);
        }
        return result.toString();
    }

    public record Establishment(String name, String activity, String address, BigDecimal latitude,
                                BigDecimal longitude) {
        public Establishment {
            name = required(name, "name");
            activity = required(activity, "activity");
            address = required(address, "address");
            if ((latitude == null) != (longitude == null)
                    || outside(latitude, 90) || outside(longitude, 180)) {
                throw invalid("Coordinates must be a valid WGS84 pair or both empty");
            }
        }

        private static boolean outside(BigDecimal value, int max) {
            return value != null && (value.abs().compareTo(BigDecimal.valueOf(max)) > 0 || value.scale() > 8);
        }
    }

    public enum TaxStatus { INCLUDED, EXCLUDED, UNKNOWN }

    public record Price(String product, String presentation, BigDecimal quantity, String unit, String currency,
                        BigDecimal amount, String unknownReason, UUID establishmentId, Boolean promotion,
                        TaxStatus taxStatus, String category, String characteristics) {
        public Price(String product, String presentation, BigDecimal quantity, String unit, String currency,
                     BigDecimal amount, String unknownReason, UUID establishmentId, Boolean promotion,
                     TaxStatus taxStatus) {
            this(product, presentation, quantity, unit, currency, amount, unknownReason, establishmentId, promotion,
                    taxStatus, null, null);
        }

        public Price {
            category = optional(category);
            characteristics = optional(characteristics);
            product = required(product, "product");
            presentation = required(presentation, "presentation");
            quantity = decimal(quantity, "quantity", false);
            unit = required(unit, "unit");
            currency = currencyCode(currency);
            amount = optionalAmount(amount);
            unknownReason = validateUnknown(amount, unknownReason);
            if (establishmentId == null || promotion == null || taxStatus == null) {
                throw invalid("Establishment, promotion and tax status are required");
            }
        }
    }

    public record Supplier(String name, String input, String location, String coverage, String contactReference,
                           String unit, BigDecimal minimumQuantity, String currency, BigDecimal amount,
                           String unknownReason, LocalDate validThrough, String delivery, String conditions,
                           String confirmationReference) {
        public Supplier(String name, String input, String location, String coverage, String contactReference,
                        String unit, BigDecimal minimumQuantity, String currency, BigDecimal amount,
                        String unknownReason, LocalDate validThrough, String delivery, String conditions) {
            this(name, input, location, coverage, contactReference, unit, minimumQuantity, currency, amount,
                    unknownReason, validThrough, delivery, conditions, null);
        }

        public Supplier {
            name = required(name, "name");
            input = required(input, "input");
            location = required(location, "location");
            coverage = required(coverage, "coverage");
            contactReference = optional(contactReference);
            unit = required(unit, "unit");
            minimumQuantity = decimal(minimumQuantity, "minimumQuantity", false);
            currency = currencyCode(currency);
            amount = optionalAmount(amount);
            unknownReason = validateUnknown(amount, unknownReason);
            delivery = optional(delivery);
            conditions = optional(conditions);
            confirmationReference = optional(confirmationReference);
            if (confirmationReference != null && (amount == null || validThrough == null
                    || !confirmationReference.matches("quote:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
                throw invalid("A confirmed quote requires a quote:<uuid> reference, amount and validity");
            }
        }
    }

    static String required(String value, String field) {
        String normalized = optional(value);
        if (normalized == null) {
            throw invalid(field + " is required");
        }
        return normalized;
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() > 1024 || value.indexOf(0) >= 0) {
            throw invalid("Text must be at most 1024 characters and cannot contain NUL");
        }
        return value.strip();
    }

    private static String currencyCode(String code) {
        try {
            return Currency.getInstance(required(code, "currency").toUpperCase(Locale.ROOT)).getCurrencyCode();
        } catch (IllegalArgumentException exception) {
            throw invalid("Currency must be an ISO 4217 code");
        }
    }

    private static String validateUnknown(BigDecimal amount, String reason) {
        if (amount == null) {
            return required(reason, "unknownReason");
        }
        if (optional(reason) != null) {
            throw invalid("unknownReason applies only to an unknown amount");
        }
        return null;
    }

    private static BigDecimal optionalAmount(BigDecimal amount) {
        return amount == null ? null : decimal(amount, "amount", true);
    }

    private static BigDecimal decimal(BigDecimal value, String field, boolean allowZero) {
        int minimumSign = allowZero ? 0 : 1;
        if (value == null || value.signum() < minimumSign || value.scale() > 6
                || (long) value.precision() - value.scale() > 12) {
            throw invalid(field + " must be a valid decimal with up to 12 integer and 6 fractional digits");
        }
        return value.stripTrailingZeros();
    }
}
