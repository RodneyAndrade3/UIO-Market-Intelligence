package ec.uio.accountsaccess.domain;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

/** Constructed by a trusted adapter only after provider signature/claim verification. */
public record ExternalIdentity(String issuer, UUID subject) implements Serializable {
    public ExternalIdentity {
        Objects.requireNonNull(issuer);
        Objects.requireNonNull(subject);
        if (issuer.isBlank()) throw new IllegalArgumentException("Issuer is required");
    }
}
