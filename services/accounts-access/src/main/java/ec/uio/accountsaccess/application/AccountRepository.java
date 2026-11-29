package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.util.Optional;

public interface AccountRepository {
    Optional<Account> findByIdentity(ExternalIdentity identity);
}
