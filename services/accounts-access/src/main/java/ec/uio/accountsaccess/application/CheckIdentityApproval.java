package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.ExternalIdentity;

public final class CheckIdentityApproval {
    private final IdentityApprovalRepository approvals;
    private final IdentityDirectory directory;

    public CheckIdentityApproval(IdentityApprovalRepository approvals, IdentityDirectory directory) {
        this.approvals = approvals;
        this.directory = directory;
    }

    public void check(ExternalIdentity identity, String bearer) {
        var approved = approvals.approved(identity);
        if (approved.isEmpty() || !approved.equals(directory.current(identity, bearer))) {
            throw new ResolveAccount.AccountUnavailable();
        }
    }
}
