package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.domain.Account;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "uio.audit.enabled", havingValue = "true")
public class AuditGrants {
    private static final String QUERY = """
            select g.event_id, g.resource_kind, g.resource_id, g.valid_until
            from accounts.audit_read_grant g
            join accounts.account a on a.id = g.account_id
            join accounts.external_identity i on i.account_id = a.id
            where a.id = ? and i.issuer = ? and i.subject = ? and a.active and i.email_verified
              and exists (select 1 from accounts.account_role r where r.account_id = a.id)
              and g.environment = ? and g.revoked_at is null
              and g.valid_from <= current_timestamp and current_timestamp < g.valid_until
            """;
    private final JdbcTemplate jdbc;

    private final AuditTarget target;

    public record Permission(UUID event, String kind, UUID resource, Instant until, AuditTarget target) {}

    public AuditGrants(JdbcTemplate jdbc, AuditTarget target) {
        this.jdbc = jdbc;
        this.target = target;
    }

    public Optional<Permission> lookup(Account account, UUID eventId) {
        if (account == null || !account.canSignIn()) return Optional.empty();
        var identity = account.identity();
        // The optional, bounded availability query never returns the event ID to the client.
        var sql = QUERY + (eventId == null ? " limit 1" : " and g.event_id = ?");
        Object[] arguments = eventId == null
                ? new Object[] {account.id(), identity.issuer(), identity.subject(), target.name()}
                : new Object[] {account.id(), identity.issuer(), identity.subject(), target.name(), eventId};
        return jdbc.query(sql, (rs, row) -> new Permission(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class), rs.getTimestamp(4).toInstant(), target), arguments).stream().findFirst();
    }
}
