package ec.uio.accountsaccess.domain;

import java.io.Serializable;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record Account(UUID id, ExternalIdentity identity, boolean active,
                      boolean emailVerified, Set<Role> roles) implements Serializable {
    public enum Role { STUDY_OWNER, ADMIN, OPERATOR }

    public Account {
        Objects.requireNonNull(id);
        Objects.requireNonNull(identity);
        roles = Set.copyOf(roles);
    }

    public boolean canSignIn() { return active && emailVerified && !roles.isEmpty(); }
}
