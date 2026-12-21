package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.application.AccountRepository;
import ec.uio.accountsaccess.application.IdentityApprovalRepository;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OwnerEnrollment {
    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final IdentityApprovalRepository approvals;

    public OwnerEnrollment(JdbcTemplate jdbc, AccountRepository accounts,
                           IdentityApprovalRepository approvals) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.approvals = approvals;
    }

    @Transactional
    public void enroll(ExternalIdentity identity, ProviderIdentity verified) {
        if (!Set.of("email", "google", "azure").contains(verified.provider())) throw new ResolveAccount.AccountUnavailable();
        // Serialize first access for this subject. A conflicting provider ID also rolls back the new account.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> { }, identity.issuer() + "/" + identity.subject());
        var existing = accounts.findByIdentity(identity);
        if (existing.isPresent()) {
            var account = existing.get();
            if (!account.canSignIn() || !account.roles().equals(Set.of(Account.Role.STUDY_OWNER))
                    || !approvals.approved(identity).equals(Set.of(verified))) {
                throw new ResolveAccount.AccountUnavailable();
            }
            return;
        }
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts.account(id,active) VALUES (?,TRUE)", id);
        jdbc.update("""
                INSERT INTO accounts.external_identity(issuer,subject,account_id,email_verified)
                VALUES (?,?,?,TRUE)
                """, identity.issuer(), identity.subject(), id);
        jdbc.update("INSERT INTO accounts.account_role(account_id,role) VALUES (?, 'STUDY_OWNER')", id);
        jdbc.update("""
                INSERT INTO accounts.approved_provider_identity(issuer,subject,provider,identity_id)
                VALUES (?,?,?,?)
                """, identity.issuer(), identity.subject(), verified.provider(), verified.id());
    }
}
