package ec.uio.analysis.adapters.out;

import ec.uio.analysis.adapters.out.AnalysisJournal.Authorization;
import ec.uio.analysis.application.GapAssessments.PrivateResourceNotFound;
import ec.uio.analysis.domain.StudyCut;
import ec.uio.contracts.evidence.v1.SourceRightsGrpc;
import ec.uio.contracts.evidence.v1.VisibleSourcesRequest;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import io.grpc.Channel;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class StudyChecks {
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub studies;
    private final SourceRightsGrpc.SourceRightsBlockingStub sources;

    public StudyChecks(Channel studies, Channel evidence) {
        this.studies = StudyAuthorizationGrpc.newBlockingStub(studies);
        this.sources = SourceRightsGrpc.newBlockingStub(evidence);
    }

    public Authorization resolve(StudyAccess access, boolean write) {
        var scope = resolveScope(access, write);
        var pinned = access.toBuilder().setExpected(scope.getRevision()).build();
        return new Authorization(UUID.fromString(scope.getStudyId()), UUID.fromString(scope.getOwnerAccountId()),
                scope.getRevision().getStudyVersion(), scope.getActivityCode(), scope.getSynthetic(), write,
                cut -> confirm(pinned, scope, write, cut));
    }

    private AuthorizedStudyScope resolveScope(StudyAccess access, boolean write) {
        var actor = access.getActor();
        if (!actor.getActive() || !actor.getVerified() || !actor.getRolesList().contains("STUDY_OWNER")
                || actor.getIssuer().isBlank()) throw new PrivateResourceNotFound();
        if (write && !access.hasExpected()) throw new IllegalArgumentException("REVISION_REQUIRED");
        var request = ResolveStudyScopeRequest.newBuilder().setAccess(access)
                .setOperation(write ? StudyOperation.ANALYSIS_WRITE : StudyOperation.ANALYSIS_READ).build();
        var scope = studies.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(request);
        if (!scope.getStudyId().equals(access.getStudyId())
                || !scope.getOwnerAccountId().equals(actor.getAccountId())) throw new PrivateResourceNotFound();
        if (!"Draft".equals(scope.getState()) || !scope.hasRevision() || scope.getRevision().getStudyVersion() < 1
                || (access.hasExpected() && !access.getExpected().equals(scope.getRevision()))) {
            throw new IllegalStateException("STALE_STUDY");
        }
        return scope;
    }

    private void confirm(StudyAccess pinned, AuthorizedStudyScope scope, boolean write, StudyCut cut) {
        if (!pinned.getStudyId().equals(cut.key().studyId().toString())) throw new PrivateResourceNotFound();
        var ids = cut.observations().stream().map(row -> row.source().id().toString()).collect(Collectors.toSet());
        if (ids.size() > 1000) throw new IllegalArgumentException("SOURCE_LIMIT");
        if (!ids.isEmpty()) {
            var allowed = sources.withDeadlineAfter(2, TimeUnit.SECONDS).visibleSources(
                    VisibleSourcesRequest.newBuilder().setAccess(pinned).addAllSourceIds(ids).build());
            if (!Set.copyOf(allowed.getVisibleSourceIdsList()).equals(ids)) throw new PrivateResourceNotFound();
        }
        if (!resolveScope(pinned, write).equals(scope)) {
            throw new IllegalStateException("STALE_STUDY");
        }
    }
}
