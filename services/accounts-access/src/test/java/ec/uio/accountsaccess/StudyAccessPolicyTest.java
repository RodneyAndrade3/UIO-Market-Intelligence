package ec.uio.accountsaccess;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.StudyAccessPolicy;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StudyAccessPolicyTest {
    final StudyAccessPolicy policy = new StudyAccessPolicy();
    final ExternalIdentity identity = new ExternalIdentity("https://provider.example.test/auth/v1", UUID.randomUUID());
    final UUID owner = UUID.randomUUID();
    final StudyAccessPolicy.StudyScope study = new StudyAccessPolicy.StudyScope(UUID.randomUUID(), owner);

    @ParameterizedTest @EnumSource(StudyAccessPolicy.Operation.class)
    void checksOwnerAndExactNestedStudyForEveryOperation(StudyAccessPolicy.Operation operation) {
        var actor = new Account(owner, identity, true, true, Set.of(Account.Role.STUDY_OWNER));
        var resource = new StudyAccessPolicy.ResourceScope(UUID.randomUUID(), study.studyId());
        assertThatCode(() -> policy.requireResource(actor, study, resource, operation)).doesNotThrowAnyException();
        var foreign = new Account(UUID.randomUUID(), identity, true, true, Set.of(Account.Role.STUDY_OWNER, Account.Role.ADMIN));
        assertThatThrownBy(() -> policy.requireResource(foreign, study, resource, operation))
                .isInstanceOf(StudyAccessPolicy.PrivateResourceNotFound.class).hasMessage("Resource not found");
        var nestedInAnotherStudy = new StudyAccessPolicy.ResourceScope(resource.resourceId(), UUID.randomUUID());
        assertThatThrownBy(() -> policy.requireResource(actor, study, nestedInAnotherStudy, operation))
                .isInstanceOf(StudyAccessPolicy.PrivateResourceNotFound.class);
        for (var denied : List.of(
                new Account(owner, identity, true, true, Set.of(Account.Role.ADMIN)),
                new Account(owner, identity, true, true, Set.of(Account.Role.OPERATOR)),
                new Account(owner, identity, false, true, actor.roles()),
                new Account(owner, identity, true, false, actor.roles()))) {
            assertThatThrownBy(() -> policy.requireOwner(denied, study, operation))
                    .isInstanceOf(StudyAccessPolicy.PrivateResourceNotFound.class);
        }
    }
}
