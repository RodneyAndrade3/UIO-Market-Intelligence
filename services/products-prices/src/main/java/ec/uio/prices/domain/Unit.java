package ec.uio.prices.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

public enum Unit {
    kg(1), g(1000), l(1), ml(1000), unit(1);

    private final BigDecimal perBase;

    Unit(int perBase) {
        this.perBase = BigDecimal.valueOf(perBase);
    }

    public static Unit parse(String code) {
        return switch (code.strip().toLowerCase(Locale.ROOT)) {
            case "kg" -> kg;
            case "g" -> g;
            case "l" -> l;
            case "ml" -> ml;
            case "unit", "units", "u", "unidad" -> unit;
            default -> throw new IllegalArgumentException("INVALID_PRICE_FIELDS");
        };
    }

    public Unit base() {
        return switch (this) {
            case kg, g -> kg;
            case l, ml -> l;
            case unit -> unit;
        };
    }

    public BigDecimal normalize(Price price) {
        var source = parse(price.unit());
        if (source.base() != base()) throw new IllegalArgumentException("INCOMPATIBLE_UNIT");
        return price.amount().multiply(source.perBase)
                .divide(price.quantity().multiply(perBase), 24, RoundingMode.HALF_EVEN).stripTrailingZeros();
    }
}
