package ec.uio.analysis.adapters.in;

import ec.uio.analysis.adapters.out.AnalysisJournal;
import ec.uio.analysis.adapters.out.StudyChecks;
import ec.uio.contracts.analysis.v1.AnalysisSnapshot;
import ec.uio.contracts.analysis.v1.AnalysisSnapshotsGrpc;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.stub.StreamObserver;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Map only conclusions derived by the gap rules. Never invent observations or sample sizes. */
public final class SnapshotRpc extends AnalysisSnapshotsGrpc.AnalysisSnapshotsImplBase {
    private final StudyChecks checks;
    private final AnalysisJournal journal;

    public SnapshotRpc(StudyChecks checks, AnalysisJournal journal) {
        this.checks = checks;
        this.journal = journal;
    }

    @Override public void getSnapshot(StudyAccess access, StreamObserver<AnalysisSnapshot> result) {
        GapRpc.respond(result, () -> {
            var auth = checks.resolve(access, false);
            var current = journal.read(auth, null);
            return AnalysisSnapshot.newBuilder().setSnapshotJson(encode(current, auth.owner())).build();
        });
    }

    private record Finding(String kind, String text, Map<String, String> source, Object sample) {}

    private static String encode(AnalysisJournal.Entry entry, UUID owner) {
        var cut = entry.plan().cut();
        var key = cut.key();
        var version = Map.of("snapshotId", entry.snapshotId(), "studyVersion", key.studyVersion(),
                "evidenceVersion", key.evidenceVersion(), "cutoff", entry.cutoff().toString());
        var study = Map.of("id", key.studyId(), "ownerAccountId", owner, "cut", version);
        var findings = new ArrayList<Finding>();
        var source = Map.of("reference", "analysis/" + entry.snapshotId(), "version",
                Long.toString(entry.plan().revision()), "observedOn",
                entry.cutoff().atZone(ZoneOffset.UTC).toLocalDate().toString(), "rights", "Private owner review only");
        for (var recommendation : entry.plan().recommendations()) {
            var gap = recommendation.gap();
            findings.add(new Finding("INTERPRETATION", gap.topic() + ": " + gap.reason(), source, null));
            for (var audience : gap.audienceHypotheses()) {
                findings.add(new Finding("AUDIENCE_HYPOTHESIS", audience, source, null));
            }
        }
        return GapRpc.JSON.writeValueAsString(Map.of("study", study, "geographicCoverage",
                cut.context().coverage().name(), "limitations", List.of("Only gap assessments are included.",
                "Geographic proximity does not demonstrate demand."), "findings", Map.of("GAPS", findings)));
    }
}
