package ec.uio.studies.adapters.in;

import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.studies.application.StudyScopeLookup;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.UUID;

final class StudyAuthorizationGrpcService extends StudyAuthorizationGrpc.StudyAuthorizationImplBase {
    private final StudyScopeLookup lookup;

    StudyAuthorizationGrpcService(StudyScopeLookup lookup) {
        this.lookup = lookup;
    }

    @Override
    public void resolveStudyScope(ResolveStudyScopeRequest request, StreamObserver<AuthorizedStudyScope> response) {
        try {
            response.onNext(resolve(request));
            response.onCompleted();
        } catch (StatusRuntimeException error) {
            response.onError(error);
        } catch (RuntimeException error) {
            response.onError(Status.UNAVAILABLE.withDescription("STUDY_AUTHORIZATION_UNAVAILABLE").asRuntimeException());
        }
    }

    private AuthorizedStudyScope resolve(ResolveStudyScopeRequest request) {
        StudyOperation operation = request.getOperation();
        String requiredIdentity = switch (operation) {
            case GEOGRAPHIC_READ, GEOGRAPHIC_WRITE -> "spiffe://uio/ms-03";
            case EVIDENCE_READ, EVIDENCE_WRITE -> "spiffe://uio/ms-04";
            default -> throw Status.INVALID_ARGUMENT.withDescription("INVALID_STUDY_OPERATION").asRuntimeException();
        };
        if (!requiredIdentity.equals(ServiceIdentityInterceptor.IDENTITY.get())) {
            throw Status.PERMISSION_DENIED.withDescription("STUDY_OPERATION_FORBIDDEN").asRuntimeException();
        }
        var access = request.getAccess();
        var actor = access.getActor();
        if (!actor.getActive() || !actor.getVerified() || !actor.getRolesList().contains("STUDY_OWNER")
                || actor.getIssuer().isBlank()) {
            throw Status.PERMISSION_DENIED.withDescription("STUDY_OWNER_REQUIRED").asRuntimeException();
        }
        uuid(actor.getSubject());
        var study = lookup.find(uuid(access.getStudyId()), uuid(actor.getAccountId())).orElseThrow(
                () -> Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND").asRuntimeException());
        if (!"Draft".equals(study.state())) {
            throw failed("STUDY_STATE_FORBIDDEN");
        }
        var revision = StudyRevision.newBuilder().setStudyVersion(study.version()).setControlEpoch(study.epoch())
                .setScopeReference(study.reference()).setScopeVersion(study.scopeVersion()).build();
        if ((operation == StudyOperation.GEOGRAPHIC_WRITE || operation == StudyOperation.EVIDENCE_WRITE)
                && !access.hasExpected()) {
            throw Status.INVALID_ARGUMENT.withDescription("STUDY_REVISION_REQUIRED").asRuntimeException();
        }
        if (access.hasExpected() && !revision.equals(access.getExpected())) {
            throw failed("STALE_STUDY_SCOPE");
        }
        if (!study.synthetic() || !"synthetic:quito-pilot".equals(study.reference()) || study.scopeVersion() != 1) {
            throw failed("STUDY_SCOPE_UNAVAILABLE");
        }
        return AuthorizedStudyScope.newBuilder().setStudyId(study.studyId().toString())
                .setOwnerAccountId(study.ownerId().toString()).setState(study.state()).setRevision(revision)
                .setCenterLatitude(-0.2202).setCenterLongitude(-78.5123).setMaxRadiusM(3000)
                .setActivityCode("cafeteria").setCoverage("Synthetic Quito scope, 3000 m. Actual coverage unverified.")
                .setSynthetic(true).build();
    }

    private static StatusRuntimeException failed(String reason) {
        return Status.FAILED_PRECONDITION.withDescription(reason).asRuntimeException();
    }

    private static UUID uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // Use the same response for all malformed IDs.
        }
        throw Status.INVALID_ARGUMENT.withDescription("INVALID_ID").asRuntimeException();
    }
}
