package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.io.Serial;

public final class ResolveAccount {
    private final AccountRepository accounts;
    public ResolveAccount(AccountRepository accounts) { this.accounts = accounts; }

    public Account resolve(ExternalIdentity verifiedIdentity) {
        return accounts.findByIdentity(verifiedIdentity).filter(Account::canSignIn)
                .orElseThrow(AccountUnavailable::new);
    }

    public static final class AccountUnavailable extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
        public AccountUnavailable() { super("Account unavailable"); }
    }
}
