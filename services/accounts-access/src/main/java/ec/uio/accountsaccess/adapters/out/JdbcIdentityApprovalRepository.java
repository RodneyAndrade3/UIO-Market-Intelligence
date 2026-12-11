package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.IdentityApprovalRepository;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcIdentityApprovalRepository implements IdentityApprovalRepository {
    private final JdbcTemplate jdbc;
    public JdbcIdentityApprovalRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public Set<ProviderIdentity> approved(ExternalIdentity identity) {
        return new HashSet<>(jdbc.query("""
                SELECT provider, identity_id FROM accounts.approved_provider_identity
                WHERE issuer = ? AND subject = ?
                """, (rs, row) -> new ProviderIdentity(rs.getString("provider"), rs.getObject("identity_id", UUID.class)),
                identity.issuer(), identity.subject()));
    }
}
