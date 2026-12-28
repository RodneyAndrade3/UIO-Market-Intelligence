package ec.uio.surveys.adapters.out;

import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.surveys.domain.Questionnaire;
import ec.uio.surveys.domain.Questionnaire.Actor;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.Questionnaire.Study;
import io.grpc.Channel;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Resolve every private operation against MS-02, never against supplied study metadata. */
public final class StudyAuthorization {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub client;

    public record Owner(Actor actor, Study study) {}

    public StudyAuthorization(Channel studies) {
        client = StudyAuthorizationGrpc.newBlockingStub(studies);
    }

    public Owner resolve(StudyAccess access, boolean write) {
        if (write && !access.hasExpected()) throw new IllegalArgumentException("STUDY_REVISION_REQUIRED");
        var request = ResolveStudyScopeRequest.newBuilder().setAccess(access)
                .setOperation(write ? StudyOperation.SURVEY_WRITE : StudyOperation.SURVEY_READ).build();
        return verify(access, client.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(request));
    }

    static Owner verify(StudyAccess access, AuthorizedStudyScope scope) {
        var caller = access.getActor();
        if (!scope.getStudyId().equals(access.getStudyId())
                || !scope.getOwnerAccountId().equals(caller.getAccountId())) {
            throw new PrivateResourceNotFound();
        }
        var actor = new Actor(UUID.fromString(caller.getAccountId()), caller.getActive(),
                caller.getVerified(), caller.getRolesList().contains("STUDY_OWNER"));
        var study = new Study(UUID.fromString(scope.getStudyId()), UUID.fromString(scope.getOwnerAccountId()));
        Questionnaire.requireOwner(actor, study);
        if (!"Draft".equals(scope.getState()) || !scope.hasRevision()
                || (access.hasExpected() && !access.getExpected().equals(scope.getRevision()))) {
            throw new IllegalStateException("STALE_STUDY_SCOPE");
        }
        return new Owner(actor, study);
    }
}
