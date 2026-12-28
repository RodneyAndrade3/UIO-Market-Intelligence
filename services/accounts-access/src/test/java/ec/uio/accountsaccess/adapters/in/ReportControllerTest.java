package ec.uio.accountsaccess.adapters.in;

import static ec.uio.accountsaccess.adapters.in.GapCommands.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Cut;
import ec.uio.contracts.reports.v1.ExpectedRevision;
import ec.uio.contracts.reports.v1.ReportReply;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.StatusRuntimeException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ReportControllerTest {
    private final UUID id = UUID.randomUUID();
    private final String owner = UUID.randomUUID().toString();
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(UUID.randomUUID().toString())
            .setActor(Actor.newBuilder().setAccountId(owner)).build();
    private final ExpectedRevision ref = ExpectedRevision.newBuilder().setRevisionId(UUID.randomUUID().toString())
            .setVersion(7).setDigest("a".repeat(64)).build();
    private final Cut cut = new Cut(3, 2, 5);

    private ReportReply reviewed(String reviewer, String digest) {
        var revision = JSON.createObjectNode().put("digest", ref.getDigest());
        revision.putObject("content").put("revisionId", ref.getRevisionId()).put("reportId", id.toString())
                .put("version", 7).putObject("study").put("ownerAccountId", owner).put("id", access.getStudyId())
                .putObject("cut").put("studyVersion", 3).put("evidenceVersion", 2);
        revision.putObject("review").put("reviewerId", reviewer).putObject("approved")
                .put("version", 7).put("revisionId", ref.getRevisionId()).put("digest", digest);
        return ReportReply.newBuilder().setCurrent(ref).setReportId(id.toString()).setStatus("REVIEWED")
                .setRevisionJson(JSON.writeValueAsString(revision)).build();
    }

    @Test void requiresExactReviewForTheCurrentStudyAndEvidence() {
        var row = reviewed(owner, ref.getDigest());
        assertThat(ReportController.validate(access, id, 7, cut, row).path("digest").stringValue())
                .isEqualTo(ref.getDigest());
        assertThatThrownBy(() -> ReportController.validate(access, id, 7, new Cut(3, 3, 5), row))
                .isInstanceOf(StatusRuntimeException.class);
        assertThatThrownBy(() -> ReportController.validate(access, id, 6, cut, row))
                .isInstanceOf(StatusRuntimeException.class);
        assertThatThrownBy(() -> ReportController.validate(access, UUID.randomUUID(), 7, cut, row))
                .isInstanceOf(StatusRuntimeException.class);
        assertThatThrownBy(() -> ReportController.validate(access, id, 7, cut, reviewed(owner, "b".repeat(64))))
                .isInstanceOf(StatusRuntimeException.class);
        assertThatThrownBy(() -> ReportController.validate(access, id, 7, cut, reviewed("other", ref.getDigest())))
                .isInstanceOf(StatusRuntimeException.class);
    }

    @Test void acceptsOnlyOwnerNotesWithoutEvidenceOrActorFields() {
        var list = JSON.createArrayNode();
        var note = list.addObject().put("topic", "PRICES").put("text", "Owner observation");
        assertThat(ReportCommands.notes(list)).hasSize(1);
        note.put("source", "forged");
        assertThatThrownBy(() -> ReportCommands.notes(list)).isInstanceOf(IllegalArgumentException.class);
        note.remove("source");
        note.put("topic", "UNSUPPORTED");
        assertThatThrownBy(() -> ReportCommands.notes(list)).isInstanceOf(IllegalArgumentException.class);
        note.put("topic", "PRICES").put("text", "x".repeat(2049));
        assertThatThrownBy(() -> ReportCommands.notes(list)).isInstanceOf(IllegalArgumentException.class);
        var request = new MockHttpServletRequest();
        request.setContent(JSON.writeValueAsBytes(JSON.createObjectNode().put("actor", owner)));
        assertThatThrownBy(() -> ReportCommands.body(request)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsTicketsInQueriesMalformedIdsAndOversizedBodies() {
        var request = new MockHttpServletRequest();
        request.setQueryString("ticket=forbidden");
        assertThatThrownBy(() -> ReportCommands.body(request)).isInstanceOf(IllegalArgumentException.class);
        request.setQueryString(null);
        request.setContent(new byte[1024 * 1024 + 1]);
        assertThatThrownBy(() -> ReportCommands.body(request)).isInstanceOf(GapCommands.TooLarge.class);
        var item = JSON.createObjectNode().put("version", 1).put("digest", ref.getDigest()).put("revisionId", "1-2-3-4-5");
        assertThatThrownBy(() -> ReportCommands.expected(item)).isInstanceOf(IllegalArgumentException.class);
    }
}
