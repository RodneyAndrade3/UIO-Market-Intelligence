package ec.uio.studies.adapters.out;

import ec.uio.studies.application.ScopeCatalog;
import java.io.IOException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Versioned synthetic scope shared by study creation and study authorization. */
@Component
public final class SyntheticScopeCatalog implements ScopeCatalog {
    private final Scope fixture;
    public SyntheticScopeCatalog() throws IOException {
        try (var input = new ClassPathResource("contracts/study-scope-v1.json").getInputStream()) {
            fixture = new JsonMapper().readValue(input, Scope.class);
        }
        if (!fixture.synthetic() || !"SYNTHETIC_UNVERIFIED".equals(fixture.status())
                || !validCoordinate(fixture.centerLatitude(), 90) || !validCoordinate(fixture.centerLongitude(), 180)
                || fixture.maxRadiusM() < 100 || fixture.maxRadiusM() > 3000
                || fixture.activityCode() == null || fixture.activityCode().isBlank()) {
            throw new IllegalStateException("Invalid synthetic scope fixture");
        }
    }

    private static boolean validCoordinate(Double value, int limit) {
        return value != null && Double.isFinite(value) && Math.abs(value) <= limit;
    }

    @Override public Scope resolve(String reference, int version) {
        if (!fixture.reference().equals(reference)) throw new IllegalArgumentException("UNKNOWN_GEOGRAPHIC_REFERENCE");
        if (fixture.version() != version) throw new IllegalArgumentException("UNSUPPORTED_GEOGRAPHIC_VERSION");
        return fixture;
    }
}
