package ec.uio.evidence.adapters.out;

import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.evidence.application.StudyAuthorization;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.Records.Fence;
import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class StudyContract implements StudyAuthorization {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub authority;

    public StudyContract(Channel channel) {
        authority = StudyAuthorizationGrpc.newBlockingStub(channel);
    }

    @Override
    public Authorized resolve(Access access, Operation operation) {
        try {
            var result = authority.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(
                    ResolveStudyScopeRequest.newBuilder().setAccess(envelope(access))
                            .setOperation(operation == Operation.READ ? StudyOperation.EVIDENCE_READ
                                    : StudyOperation.EVIDENCE_WRITE).build());
            if (!result.hasRevision()) {
                throw unavailable();
            }
            StudyRevision revision = result.getRevision();
            return new Authorized(UUID.fromString(result.getStudyId()), UUID.fromString(result.getOwnerAccountId()),
                    new Fence(revision.getStudyVersion(), revision.getControlEpoch(), revision.getScopeReference(),
                            revision.getScopeVersion()), result.getActivityCode(),
                    new StudyArea(result.getCenterLatitude(), result.getCenterLongitude(), result.getMaxRadiusM()));
        } catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case NOT_FOUND, PERMISSION_DENIED, UNAUTHENTICATED -> EvidenceProblem.hidden();
                case ABORTED, FAILED_PRECONDITION -> EvidenceProblem.conflict("Study revision or lifecycle changed");
                case INVALID_ARGUMENT -> EvidenceProblem.invalid("Invalid study authorization request");
                default -> unavailable();
            };
        } catch (IllegalArgumentException invalidReply) {
            throw unavailable();
        }
    }

    static StudyAccess envelope(Access access) {
        var verified = access.actor();
        var result = StudyAccess.newBuilder().setStudyId(access.studyId().toString())
                .setActor(ec.uio.contracts.studies.v1.Actor.newBuilder()
                        .setAccountId(verified.accountId().toString()).setIssuer(verified.issuer())
                        .setSubject(verified.subject().toString()).setActive(true).setVerified(true)
                        .addAllRoles(verified.roles()).setCorrelationId(verified.correlationId()));
        Fence revision = access.expected();
        if (revision != null) {
            result.setExpected(StudyRevision.newBuilder().setStudyVersion(revision.studyVersion())
                    .setControlEpoch(revision.controlEpoch()).setScopeReference(revision.scopeRef())
                    .setScopeVersion(Math.toIntExact(revision.scopeVersion())));
        }
        return result.build();
    }

    private static EvidenceProblem unavailable() {
        return new EvidenceProblem(EvidenceProblem.Kind.UNAVAILABLE, "Study authorization is unavailable");
    }
}
