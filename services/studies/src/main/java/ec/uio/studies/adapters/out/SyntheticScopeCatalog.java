package ec.uio.studies.adapters.out;

import ec.uio.studies.application.ScopeCatalog;
import java.io.IOException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Contract fixture only. No MS-03 records, provider requests or real validation. */
@Component
public final class SyntheticScopeCatalog implements ScopeCatalog {
    private final Scope fixture;
    public SyntheticScopeCatalog() throws IOException {
        try (var input = new ClassPathResource("contracts/study-scope-v1.json").getInputStream()) {
            fixture = new JsonMapper().readValue(input, Scope.class);
        }
        if (!fixture.synthetic() || !"SYNTHETIC_UNVERIFIED".equals(fixture.status())) {
            throw new IllegalStateException("Invalid synthetic scope fixture");
        }
    }
    @Override public Scope resolve(String reference, int version) {
        if (!fixture.reference().equals(reference)) throw new IllegalArgumentException("UNKNOWN_GEOGRAPHIC_REFERENCE");
        if (fixture.version() != version) throw new IllegalArgumentException("UNSUPPORTED_GEOGRAPHIC_VERSION");
        return fixture;
    }
}
