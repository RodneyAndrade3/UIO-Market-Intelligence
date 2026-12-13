package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.AccountRepository;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcAccountRepository implements AccountRepository {
    private final JdbcTemplate jdbc;
    public JdbcAccountRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public Optional<Account> findByIdentity(ExternalIdentity identity) {
        // One statement observes account status, confirmed identity and roles consistently.
        return jdbc.query("""
                SELECT a.id, a.active, i.email_verified, r.role
                FROM accounts.external_identity i JOIN accounts.account a ON a.id = i.account_id
                LEFT JOIN accounts.account_role r ON r.account_id = a.id
                WHERE i.issuer = ? AND i.subject = ?
                """, rs -> {
            UUID id = null;
            boolean active = false;
            boolean verified = false;
            var roles = EnumSet.noneOf(Account.Role.class);
            while (rs.next()) {
                id = rs.getObject("id", UUID.class);
                active = rs.getBoolean("active");
                verified = rs.getBoolean("email_verified");
                String role = rs.getString("role");
                if (role != null) roles.add(Account.Role.valueOf(role));
            }
            return id == null ? Optional.empty()
                    : Optional.of(new Account(id, identity, active, verified, roles));
        }, identity.issuer(), identity.subject());
    }
}
