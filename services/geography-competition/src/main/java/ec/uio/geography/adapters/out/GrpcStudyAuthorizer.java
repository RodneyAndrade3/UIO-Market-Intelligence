package ec.uio.geography.adapters.out;

import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.geography.application.StudyAuthorizer;
import ec.uio.geography.domain.Geography.Access;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Rejection;
import ec.uio.geography.domain.Geography.Revision;
import ec.uio.geography.domain.Geography.Scope;
import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import java.util.concurrent.TimeUnit;

public final class GrpcStudyAuthorizer implements StudyAuthorizer {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub studies;

    public GrpcStudyAuthorizer(Channel channel) {
        this.studies = StudyAuthorizationGrpc.newBlockingStub(channel);
    }

    @Override
    public Scope resolve(Access access, boolean write) {
        var actor = access.actor();
        var input = StudyAccess.newBuilder().setStudyId(access.studyId().toString()).setActor(Actor.newBuilder()
                .setAccountId(actor.accountId().toString()).setIssuer(actor.issuer()).setSubject(actor.subject().toString())
                .setActive(actor.active()).setVerified(actor.verified()).addAllRoles(actor.roles())
                .setCorrelationId(actor.correlationId()));
        if (access.expected() != null) input.setExpected(revisionMessage(access.expected()));
        try {
            var response = studies.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(
                    ResolveStudyScopeRequest.newBuilder().setAccess(input)
                            .setOperation(write ? StudyOperation.GEOGRAPHIC_WRITE : StudyOperation.GEOGRAPHIC_READ).build());
            var revision = response.getRevision();
            if (!response.getStudyId().equals(access.studyId().toString())
                    || !response.getOwnerAccountId().equals(actor.accountId().toString())
                    || !"Draft".equals(response.getState())
                    || response.getMaxRadiusM() < 100 || response.getMaxRadiusM() > 3000
                    || (!response.getSynthetic() && (!"owner:quito".equals(revision.getScopeReference())
                        || revision.getScopeVersion() != 1 || !"cafeteria".equals(response.getActivityCode())))
                    || (input.hasExpected() && !revision.equals(input.getExpected()))) {
                throw new Rejection(Problem.STALE, "STALE_STUDY_SCOPE");
            }
            return new Scope(access.studyId(), actor.accountId(), response.getState(),
                    new Revision(revision.getStudyVersion(), revision.getControlEpoch(),
                            revision.getScopeReference(), revision.getScopeVersion()),
                    new Point(response.getCenterLatitude(), response.getCenterLongitude()),
                    response.getMaxRadiusM(), response.getActivityCode(), response.getCoverage(), response.getSynthetic());
        } catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case NOT_FOUND -> new Rejection(Problem.NOT_FOUND, "PRIVATE_RESOURCE_NOT_FOUND");
                case FAILED_PRECONDITION -> new Rejection(Problem.STALE, "STALE_STUDY_SCOPE");
                case PERMISSION_DENIED -> new Rejection(Problem.FORBIDDEN, "STUDY_OWNER_REQUIRED");
                case INVALID_ARGUMENT -> new Rejection(Problem.INVALID, "INVALID_STUDY_ACCESS");
                default -> new Rejection(Problem.UNAVAILABLE, "STUDY_AUTHORIZATION_UNAVAILABLE");
            };
        }
    }

    public static AuthorizedStudyScope scopeMessage(Scope scope) {
        return AuthorizedStudyScope.newBuilder().setStudyId(scope.studyId().toString())
                .setOwnerAccountId(scope.ownerId().toString()).setState(scope.state())
                .setRevision(revisionMessage(scope.revision())).setCenterLatitude(scope.center().latitude())
                .setCenterLongitude(scope.center().longitude()).setMaxRadiusM(scope.maxRadiusM())
                .setActivityCode(scope.activityCode()).setCoverage(scope.coverage()).setSynthetic(scope.synthetic()).build();
    }

    private static StudyRevision revisionMessage(Revision revision) {
        return StudyRevision.newBuilder().setStudyVersion(revision.studyVersion()).setControlEpoch(revision.controlEpoch())
                .setScopeReference(revision.scopeReference()).setScopeVersion(revision.scopeVersion()).build();
    }
}
