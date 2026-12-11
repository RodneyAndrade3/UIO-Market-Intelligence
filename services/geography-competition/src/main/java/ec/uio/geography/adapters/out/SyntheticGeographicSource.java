package ec.uio.geography.adapters.out;

import ec.uio.geography.application.GeographicSource;
import ec.uio.geography.domain.Geography.Batch;
import ec.uio.geography.domain.Geography.Place;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Source;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class SyntheticGeographicSource implements GeographicSource {
    enum Scenario { COMPLETE, PARTIAL, FAILED }

    private static final Source SOURCE = new Source("synthetic-local", "quito-pilot-fixture", "1",
            "Synthetic fixture", "UIO Market Intelligence synthetic fixture",
            "Fabricated points. No real coverage, demand, demographics or profitability measured.", true);
    private static final Place NEAR = new Place("cafe-1", "SYNTHETIC Cafe A", "cafeteria", new Point(-0.2193, -78.5123));
    private static final List<Place> PLACES = List.of(NEAR, NEAR,
            new Place("cafe-2", "SYNTHETIC Cafe B", "cafeteria", new Point(-0.21929, -78.5123)),
            new Place("campus-1", "SYNTHETIC Campus", "university", new Point(-0.2198, -78.5123)),
            new Place("retail-1", "SYNTHETIC Store", "retail", new Point(-0.2200, -78.5123)),
            new Place("cafe-3", "SYNTHETIC Cafe C", "cafeteria", new Point(-0.19308, -78.5123)),
            new Place("cafe-4", "SYNTHETIC Cafe D", "cafeteria", new Point(-0.19306, -78.5123)));
    private final Scenario scenario;

    SyntheticGeographicSource(@Value("${uio.source.scenario:COMPLETE}") Scenario scenario) {
        this.scenario = scenario;
    }

    @Override
    public Source description() { return SOURCE; }

    @Override
    public Batch query(Query query) {
        return switch (scenario) {
            case COMPLETE -> new Batch(PLACES, null, false);
            case PARTIAL -> new Batch(List.of(NEAR, new Place("unknown-1", "SYNTHETIC Cafe without geometry",
                    "cafeteria", null)), "SYNTHETIC_MISSING_GEOMETRY", false);
            case FAILED -> new Batch(List.of(), "SYNTHETIC_SOURCE_UNAVAILABLE", true);
        };
    }
}
