package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.Account;
import java.util.List;

public interface ListStudiesGateway {
    record Page(List<CreateStudyGateway.Study> studies, boolean hasMore) {}
    Page list(Account actor, int offset);
}
