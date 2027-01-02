package ec.uio.suppliers.adapters.out;

import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class StudyGate {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub authority;

    private final SourceRightsGrpc.SourceRightsBlockingStub evidence;

    public StudyGate(Channel channel, Channel evidenceChannel) {
        evidence = SourceRightsGrpc.newBlockingStub(evidenceChannel);
        authority = StudyAuthorizationGrpc.newBlockingStub(channel);
    }

    public Set<UUID> visible(StudyAccess access, List<UUID> ids) {
        // A single supplier may have more than 1000 distinct sources. Share one
        // deadline across all batches and discard the whole result on failure.
        var client = evidence.withDeadlineAfter(2, TimeUnit.SECONDS);
        var allowed = new HashSet<UUID>();
        try {
            int start = 0;
            do {
                int end = Math.min(ids.size(), start + 1000);
                var result = client.visibleSources(VisibleSourcesRequest.newBuilder().setAccess(access)
                        .addAllSourceIds(ids.subList(start, end).stream().map(UUID::toString).toList()).build());
                result.getVisibleSourceIdsList().stream().map(UUID::fromString).forEach(allowed::add);
                start = end;
            } while (start < ids.size());
            return allowed;
        } catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case NOT_FOUND, PERMISSION_DENIED -> Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND")
                        .asRuntimeException();
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION.withDescription("STALE_STUDY_SCOPE")
                        .asRuntimeException();
                default -> Status.UNAVAILABLE.withDescription("SOURCE_RIGHTS_UNAVAILABLE").asRuntimeException();
            };
        }
    }

    public StudyAccess authorize(StudyAccess access, StudyOperation operation) {
        if (operation == StudyOperation.SUPPLIER_WRITE && !access.hasExpected()) {
            throw Status.INVALID_ARGUMENT.withDescription("STUDY_REVISION_REQUIRED").asRuntimeException();
        }
        try {
            var result = authority.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(
                    ResolveStudyScopeRequest.newBuilder().setAccess(access).setOperation(operation).build());
            if (!result.getStudyId().equals(access.getStudyId())
                    || !result.getOwnerAccountId().equals(access.getActor().getAccountId())
                    || !result.hasRevision() || (!result.getSynthetic() && (!"owner:quito".equals(result.getRevision().getScopeReference())
                    || result.getRevision().getScopeVersion() != 1 || !"cafeteria".equals(result.getActivityCode())
                    || result.getMaxRadiusM() < 100 || result.getMaxRadiusM() > 3000)) || !"Draft".equals(result.getState())
                    || (access.hasExpected() && !result.getRevision().equals(access.getExpected()))) {
                throw Status.FAILED_PRECONDITION.asRuntimeException();
            }
            return access.toBuilder().setExpected(result.getRevision()).build();
        } catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case NOT_FOUND -> Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND").asRuntimeException();
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION.withDescription("STALE_STUDY_SCOPE")
                        .asRuntimeException();
                case PERMISSION_DENIED -> Status.PERMISSION_DENIED.withDescription("STUDY_OWNER_REQUIRED")
                        .asRuntimeException();
                case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT.withDescription("INVALID_STUDY_ACCESS")
                        .asRuntimeException();
                default -> Status.UNAVAILABLE.withDescription("STUDY_AUTHORIZATION_UNAVAILABLE").asRuntimeException();
            };
        }
    }
}
