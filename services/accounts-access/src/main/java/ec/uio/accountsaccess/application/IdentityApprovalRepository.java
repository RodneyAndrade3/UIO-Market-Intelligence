package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.util.Set;

public interface IdentityApprovalRepository {
    Set<ProviderIdentity> approved(ExternalIdentity identity);
}
