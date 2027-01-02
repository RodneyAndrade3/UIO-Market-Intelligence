package ec.uio.prices.adapters.out;

import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.geography.v1.EstablishmentLookupGrpc;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsRequest;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import io.grpc.Channel;
import io.grpc.Status;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class StudyContracts {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub studies;
    private final EstablishmentLookupGrpc.EstablishmentLookupBlockingStub geography;

    private final SourceRightsGrpc.SourceRightsBlockingStub evidence;

    public StudyContracts(Channel studyChannel, Channel geographyChannel, Channel evidenceChannel) {
        evidence = SourceRightsGrpc.newBlockingStub(evidenceChannel);
        studies = StudyAuthorizationGrpc.newBlockingStub(studyChannel);
        geography = EstablishmentLookupGrpc.newBlockingStub(geographyChannel);
    }

    public StudyAccess authorize(StudyAccess access, StudyOperation operation) {
        if (operation == StudyOperation.PRICE_WRITE && !access.hasExpected()) {
            throw Status.INVALID_ARGUMENT.withDescription("STUDY_REVISION_REQUIRED").asRuntimeException();
        }
        var scope = studies.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(ResolveStudyScopeRequest
                .newBuilder().setAccess(access).setOperation(operation).build());
        if (!scope.getStudyId().equals(access.getStudyId())
                || !scope.getOwnerAccountId().equals(access.getActor().getAccountId())) {
            throw Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND").asRuntimeException();
        }
        if (!"Draft".equals(scope.getState()) || (!scope.getSynthetic() && (!"owner:quito".equals(scope.getRevision().getScopeReference())
                    || scope.getRevision().getScopeVersion() != 1 || !"cafeteria".equals(scope.getActivityCode())
                    || scope.getMaxRadiusM() < 100 || scope.getMaxRadiusM() > 3000)) || !scope.hasRevision()
                || (access.hasExpected() && !access.getExpected().equals(scope.getRevision()))) {
            throw Status.FAILED_PRECONDITION.withDescription("STALE_STUDY_SCOPE").asRuntimeException();
        }
        return access.toBuilder().setExpected(scope.getRevision()).build();
    }

    public Set<UUID> visible(StudyAccess access, Set<UUID> ids) {
        var result = evidence.withDeadlineAfter(2, TimeUnit.SECONDS).visibleSources(
                VisibleSourcesRequest.newBuilder().setAccess(access)
                        .addAllSourceIds(ids.stream().map(UUID::toString).toList()).build());
        return result.getVisibleSourceIdsList().stream().map(UUID::fromString).collect(Collectors.toUnmodifiableSet());
    }

    public Set<UUID> active(StudyAccess access, Set<UUID> ids) {
        if (ids.isEmpty()) return Set.of();
        var result = geography.withDeadlineAfter(2, TimeUnit.SECONDS).validateEstablishments(
                ValidateEstablishmentsRequest.newBuilder().setAccess(access)
                        .addAllEstablishmentIds(ids.stream().map(UUID::toString).toList()).build());
        return result.getActiveIdsList().stream().map(UUID::fromString).collect(Collectors.toUnmodifiableSet());
    }
}
