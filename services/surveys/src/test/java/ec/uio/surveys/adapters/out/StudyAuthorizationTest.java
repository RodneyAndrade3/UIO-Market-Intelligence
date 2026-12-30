package ec.uio.surveys.adapters.out;

import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StudyAuthorizationTest {
    private final String id = UUID.randomUUID().toString();
    private final String owner = UUID.randomUUID().toString();
    private final StudyRevision revision = StudyRevision.newBuilder().setStudyVersion(2).setControlEpoch(1)
            .setScopeReference("synthetic:quito-pilot").setScopeVersion(1).build();
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(id).setExpected(revision)
            .setActor(Actor.newBuilder().setAccountId(owner).setActive(true).setVerified(true)
                    .addRoles("STUDY_OWNER")).build();
    private final AuthorizedStudyScope scope = AuthorizedStudyScope.newBuilder().setStudyId(id)
            .setOwnerAccountId(owner).setState("Draft").setRevision(revision).build();

    @Test
    void requiresMatchingStudyAndOwnerEvenForValidRevision() {
        var verified = StudyAuthorization.verify(access, scope);
        assertEquals(owner, verified.actor().accountId().toString());
        assertEquals(id, verified.study().id().toString());
        assertThrows(PrivateResourceNotFound.class, () -> StudyAuthorization.verify(access,
                scope.toBuilder().setStudyId(UUID.randomUUID().toString()).build()));
        assertThrows(PrivateResourceNotFound.class, () -> StudyAuthorization.verify(access,
                scope.toBuilder().setOwnerAccountId(UUID.randomUUID().toString()).build()));
    }

    @Test
    void disabledUnverifiedAndAdminOnlyActorsAreDenied() {
        var actor = access.getActor();
        for (var invalid : new Actor.Builder[]{actor.toBuilder().setActive(false), actor.toBuilder().setVerified(false),
                actor.toBuilder().clearRoles().addRoles("ADMIN")}) {
            assertThrows(PrivateResourceNotFound.class,
                    () -> StudyAuthorization.verify(access.toBuilder().setActor(invalid).build(), scope));
        }
    }

    @Test
    void staleVersionInactiveStudyAndAbsentRevisionFailClosed() {
        assertThrows(IllegalStateException.class,
                () -> StudyAuthorization.verify(access, scope.toBuilder().setState("Closed").build()));
        assertThrows(IllegalStateException.class,
                () -> StudyAuthorization.verify(access, scope.toBuilder().clearRevision().build()));
        assertThrows(IllegalStateException.class, () -> StudyAuthorization.verify(access,
                scope.toBuilder().setRevision(revision.toBuilder().setControlEpoch(2)).build()));
        assertEquals(id, StudyAuthorization.verify(access.toBuilder().clearExpected().build(), scope).study().id().toString());
    }
}
