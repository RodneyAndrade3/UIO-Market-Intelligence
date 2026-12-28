package ec.uio.accountsaccess.adapters.in;

import static ec.uio.accountsaccess.adapters.in.GapCommands.JSON;

import ec.uio.contracts.evidence.v1.Action;
import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.EvidenceStudyRevision;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc.SourcesEvidenceBlockingStub;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc.StudiesBlockingStub;
import ec.uio.contracts.studies.v1.Study;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.Deadline;
import io.grpc.Status;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

// Trusted MS-02 and MS-04 projections shared by assessments and private report requests.
record AnalysisInputs(StudiesBlockingStub studies, SourcesEvidenceBlockingStub evidence) {
    Study pilot(StudyAccess access) {
        var deadline = Deadline.after(5, TimeUnit.SECONDS);
        var list = studies.withDeadline(deadline);
        int offset = 0;
        while (!deadline.isExpired()) {
            var page = list.listStudies(ListStudiesRequest.newBuilder().setActor(access.getActor()).setOffset(offset).build());
            for (var row : page.getStudiesList()) {
                if (!row.getId().equals(access.getStudyId())) continue;
                if (!row.getOwnerAccountId().equals(access.getActor().getAccountId())) {
                    throw Status.NOT_FOUND.asRuntimeException();
                }
                if (!"Draft".equals(row.getState()) || !row.getSynthetic() || row.getGeographicVersion() != 1
                        || !"synthetic:quito-pilot".equals(row.getGeographicReference())
                        || row.getObjective().isBlank() || row.getCoverage().isBlank()
                        || access.hasExpected() && (!row.getGeographicReference().equals(access.getExpected().getScopeReference())
                        || row.getGeographicVersion() != access.getExpected().getScopeVersion())) {
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
                }
                return row;
            }
            if (!page.getHasMore()) throw Status.NOT_FOUND.asRuntimeException();
            if (page.getStudiesCount() == 0) throw Status.UNAVAILABLE.asRuntimeException();
            offset = Math.addExact(offset, page.getStudiesCount());
        }
        throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    }

    JsonNode projection(StudyAccess access) {
        var revision = access.getExpected();
        var result = evidence.withDeadlineAfter(8, TimeUnit.SECONDS).execute(EvidenceRequest.newBuilder()
                .setStudyId(access.getStudyId()).setActor(access.getActor()).setAction(Action.ANALYSIS_EVIDENCE)
                .setExpected(EvidenceStudyRevision.newBuilder().setStudyVersion(revision.getStudyVersion())
                        .setControlEpoch(revision.getControlEpoch()).setScopeReference(revision.getScopeReference())
                        .setScopeVersion(revision.getScopeVersion())).build());
        if (result.getHttpStatus() != 200) {
            throw switch (result.getHttpStatus()) {
                case 403, 404 -> Status.NOT_FOUND.asRuntimeException();
                case 409 -> Status.FAILED_PRECONDITION.asRuntimeException();
                case 429 -> Status.RESOURCE_EXHAUSTED.asRuntimeException();
                default -> Status.UNAVAILABLE.asRuntimeException();
            };
        }
        try {
            var data = JSON.readTree(result.getJsonBody().toByteArray());
            GapCommands.version(data, "evidenceVersion", 0);
            if (!data.path("observations").isArray() || data.size() != 2 || data.get("observations").size() > 1000) {
                throw new IllegalArgumentException();
            }
            for (var item : data.get("observations")) {
                if (!access.getStudyId().equals(item.path("studyId").stringValue())
                        || !item.path("accepted").isBoolean() || !item.path("accepted").booleanValue()) {
                    throw new IllegalArgumentException();
                }
            }
            return data;
        } catch (JacksonException | IllegalArgumentException error) {
            throw Status.UNAVAILABLE.asRuntimeException();
        }
    }
}
