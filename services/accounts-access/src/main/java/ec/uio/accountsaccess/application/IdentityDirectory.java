package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.util.Set;

public interface IdentityDirectory {
    Set<ProviderIdentity> current(ExternalIdentity identity, String bearer);
}
