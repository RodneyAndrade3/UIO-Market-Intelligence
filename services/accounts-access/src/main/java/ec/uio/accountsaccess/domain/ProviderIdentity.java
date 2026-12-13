package ec.uio.accountsaccess.domain;

import java.util.Set;
import java.util.UUID;

public record ProviderIdentity(String provider, UUID id) {
    public ProviderIdentity {
        if (!Set.of("email", "google", "azure").contains(provider) || id == null) {
            throw new IllegalArgumentException("Unsupported provider identity");
        }
    }
}
