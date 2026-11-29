package ec.uio.accountsaccess.adapters.in.security;

import ec.uio.accountsaccess.domain.Account;
import java.io.Serial;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

public final class AccountAuthentication extends AbstractAuthenticationToken {
    @Serial private static final long serialVersionUID = 1L;
    private final Account account;
    public AccountAuthentication(Account account) {
        super(account.roles().stream().map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList());
        this.account = account;
        setAuthenticated(true);
    }
    @Override public Object getCredentials() { return ""; }
    @Override public Account getPrincipal() { return account; }
    @Override public String getName() { return account.id().toString(); }
}
