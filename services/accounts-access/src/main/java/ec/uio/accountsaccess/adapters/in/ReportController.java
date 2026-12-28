package ec.uio.accountsaccess.adapters.in;

import static ec.uio.accountsaccess.adapters.in.GapCommands.JSON;

import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Approval;
import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Cut;
import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Scope;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.analysis.v1.GapAnalysisGrpc.GapAnalysisBlockingStub;
import ec.uio.contracts.analysis.v1.PlanRequest;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc.SourcesEvidenceBlockingStub;
import ec.uio.contracts.reports.v1.CreateReport;
import ec.uio.contracts.reports.v1.EditReport;
import ec.uio.contracts.reports.v1.ReportReply;
import ec.uio.contracts.reports.v1.ReportVersion;
import ec.uio.contracts.reports.v1.ReportsGrpc.ReportsBlockingStub;
import ec.uio.contracts.reports.v1.ReviewReport;
import ec.uio.contracts.studies.v1.StudiesGrpc.StudiesBlockingStub;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.Status;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/studies/{studyId}/reports")
@ConditionalOnProperty(name = "uio.reports.enabled", havingValue = "true")
final class ReportController extends StudyQueryController implements AutoCloseable {
    private final AnalysisInputs inputs;
    private final GapAnalysisBlockingStub analysis;
    private final ReportsBlockingStub reports;
    private final PrivateDownloads downloads = new PrivateDownloads(Clock.systemUTC());

    ReportController(StudiesBlockingStub studies, SourcesEvidenceBlockingStub evidence,
                     GapAnalysisBlockingStub analysis, ReportsBlockingStub reports) {
        this.inputs = new AnalysisInputs(studies, evidence);
        this.analysis = analysis;
        this.reports = reports;
    }

    private ReportsBlockingStub client() { return reports.withDeadlineAfter(15, TimeUnit.SECONDS); }

    private static StudyAccess authorized(Account actor, UUID studyId, HttpServletRequest request) {
        if (request.getQueryString() != null) throw new IllegalArgumentException();
        return GapCommands.write(access(actor, studyId), request);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> create(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  HttpServletRequest request) {
        ReportCommands.body(request);
        var access = authorized(actor, studyId, request);
        return report(access, null, 0, () -> client().create(CreateReport.newBuilder().setAccess(access).build()));
    }

    @GetMapping("/last")
    ResponseEntity<String> last(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                HttpServletRequest request) {
        var access = authorized(actor, studyId, request);
        return report(access, null, 0, () -> client().last(access));
    }

    @GetMapping("/{reportId}/versions/{version}")
    ResponseEntity<String> read(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @PathVariable UUID reportId, @PathVariable long version, HttpServletRequest request) {
        if (version < 1) throw new IllegalArgumentException();
        var access = authorized(actor, studyId, request);
        return report(access, reportId, version, () -> client().read(reference(access, reportId, version)));
    }

    @PostMapping(path = "/{reportId}/edit", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> edit(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @PathVariable UUID reportId, HttpServletRequest request) {
        var access = authorized(actor, studyId, request);
        var body = ReportCommands.body(request, "expected", "notes");
        var expected = ReportCommands.expected(body.get("expected"));
        var command = EditReport.newBuilder().setAccess(access).setReportId(reportId.toString())
                .setExpected(expected).addAllNotes(ReportCommands.notes(body.get("notes"))).build();
        return report(access, reportId, Math.addExact(expected.getVersion(), 1), () -> client().edit(command));
    }

    @PostMapping(path = "/{reportId}/review", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> review(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  @PathVariable UUID reportId, HttpServletRequest request) {
        var access = authorized(actor, studyId, request);
        var body = ReportCommands.body(request, "expected", "confirmed");
        if (!body.get("confirmed").isBoolean() || !body.get("confirmed").booleanValue()) throw new IllegalArgumentException();
        var expected = ReportCommands.expected(body.get("expected"));
        var command = ReviewReport.newBuilder().setAccess(access).setReportId(reportId.toString())
                .setExpected(expected).setConfirmed(true).build();
        return report(access, reportId, expected.getVersion(), () -> {
            var approved = client().review(command);
            if (!approved.getCurrent().equals(expected) || !"REVIEWED".equals(approved.getStatus())) throw stale();
            return approved;
        });
    }

    @PostMapping(path = "/{reportId}/export", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PrivateDownloads.Ticket> export(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                                   @PathVariable UUID reportId, HttpServletRequest request) {
        var access = authorized(actor, studyId, request);
        var expected = ReportCommands.expected(ReportCommands.body(request, "expected").get("expected"));
        var approval = new Approval(new Scope(actor.id(), studyId, reportId), expected, current(access));
        var ticket = downloads.issue(approval, () -> {
            var ref = reviewed(access, approval);
            var pdf = client().export(ref);
            if (!expected.getDigest().equals(pdf.getDigest()) || !approval.cut().equals(current(access))) throw stale();
            return pdf.getPdf();
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ticket);
    }

    @PostMapping(path = "/{reportId}/download", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> download(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                     @PathVariable UUID reportId, HttpServletRequest request) {
        var access = authorized(actor, studyId, request);
        var scope = new Scope(actor.id(), studyId, reportId);
        var body = ReportCommands.body(request, "ticket", "offset");
        String token = ReportCommands.ticket(body);
        long offset = GapCommands.version(body, "offset", 0);
        var approval = downloads.authorize(token, scope, offset);
        try {
            if (!approval.cut().equals(current(access))) throw stale();
            reviewed(access, approval);
            if (!approval.cut().equals(current(access))) throw stale();
        } catch (RuntimeException unavailable) {
            downloads.revoke(token, scope);
            throw unavailable;
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Content-Type-Options", "nosniff").body(downloads.take(token, scope, offset));
    }

    @PostMapping(path = "/{reportId}/revoke", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> revoke(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @PathVariable UUID reportId, HttpServletRequest request) {
        String token = ReportCommands.ticket(ReportCommands.body(request, "ticket"));
        downloads.revoke(token, new Scope(actor.id(), studyId, reportId));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static ReportVersion reference(StudyAccess access, UUID id, long version) {
        return ReportVersion.newBuilder().setAccess(access).setReportId(id.toString()).setVersion(version).build();
    }

    private ReportVersion reviewed(StudyAccess access, Approval approval) {
        var ref = reference(access, approval.scope().report(), approval.revision().getVersion());
        var row = client().read(ref);
        validate(access, approval.scope().report(), ref.getVersion(), approval.cut(), row);
        if (!row.getCurrent().equals(approval.revision()) || !"REVIEWED".equals(row.getStatus())) throw stale();
        return ref;
    }

    // MS-08 may still have a plan for a previous evidence version. Do not silently regenerate it.
    private Cut current(StudyAccess access) {
        inputs.pilot(access);
        long evidence = inputs.projection(access).get("evidenceVersion").longValue();
        long study = access.getExpected().getStudyVersion();
        var reply = analysis.withDeadlineAfter(8, TimeUnit.SECONDS).getPlan(PlanRequest.newBuilder().setAccess(access)
                .setStudyVersion(study).setEvidenceVersion(evidence).build());
        try {
            var plan = JSON.readTree(reply.getPlanJson());
            var key = plan.path("cut").path("key");
            if (!access.getStudyId().equals(key.path("studyId").stringValue())
                    || !plan.path("superseded").isBoolean() || plan.get("superseded").booleanValue()
                    || study != GapCommands.version(key, "studyVersion", 1)
                    || evidence != GapCommands.version(key, "evidenceVersion", 0)) throw stale();
            return new Cut(study, evidence, GapCommands.version(plan, "revision", 1));
        } catch (JacksonException | IllegalArgumentException error) {
            throw Status.UNAVAILABLE.asRuntimeException();
        }
    }

    private ResponseEntity<String> report(StudyAccess access, UUID id, long version, Supplier<ReportReply> work) {
        var cut = current(access);
        var row = work.get();
        var data = validate(access, id, version, cut, row);
        if (!cut.equals(current(access))) throw stale();
        var value = JSON.createObjectNode().put("reportId", row.getReportId()).put("status", row.getStatus());
        value.putObject("current").put("revisionId", row.getCurrent().getRevisionId())
                .put("version", row.getCurrent().getVersion()).put("digest", row.getCurrent().getDigest());
        value.set("revision", data);
        return json(JSON.writeValueAsString(value));
    }

    static JsonNode validate(StudyAccess access, UUID id, long version, Cut cut, ReportReply row) {
        try {
            var revision = JSON.readTree(row.getRevisionJson());
            var content = revision.path("content");
            var study = content.path("study");
            var expected = row.getCurrent();
            boolean reviewed = "REVIEWED".equals(row.getStatus());
            if ((!reviewed && !"DRAFT".equals(row.getStatus()))
                    || !UUID.fromString(row.getReportId()).toString().equals(row.getReportId())
                    || id != null && !id.toString().equals(row.getReportId())
                    || !row.getReportId().equals(content.path("reportId").stringValue())
                    || !UUID.fromString(expected.getRevisionId()).toString().equals(expected.getRevisionId())
                    || !expected.getRevisionId().equals(content.path("revisionId").stringValue())
                    || version > 0 && expected.getVersion() != version
                    || expected.getVersion() != GapCommands.version(content, "version", 1)
                    || !expected.getDigest().matches("[a-f0-9]{64}")
                    || !expected.getDigest().equals(revision.path("digest").stringValue())
                    || !access.getStudyId().equals(study.path("id").stringValue())
                    || !access.getActor().getAccountId().equals(study.path("ownerAccountId").stringValue())
                    || cut.studyVersion() != GapCommands.version(study.path("cut"), "studyVersion", 1)
                    || cut.evidenceVersion() != GapCommands.version(study.path("cut"), "evidenceVersion", 0)
                    || reviewed && !access.getActor().getAccountId().equals(
                            revision.path("review").path("reviewerId").stringValue())
                    || reviewed && !expected.equals(ReportCommands.expected(revision.path("review").path("approved")))
                    || !reviewed && !revision.path("review").isNull()) throw stale();
            return revision;
        } catch (JacksonException | IllegalArgumentException error) {
            throw Status.UNAVAILABLE.asRuntimeException();
        }
    }

    private static RuntimeException stale() { return Status.FAILED_PRECONDITION.asRuntimeException(); }

    @ExceptionHandler({IllegalArgumentException.class, ArithmeticException.class, JacksonException.class})
    ResponseEntity<?> invalid(RuntimeException error) {
        return ResponseEntity.status(error instanceof GapCommands.TooLarge ? 413 : 400)
                .cacheControl(CacheControl.noStore()).body(Map.of("code", "INVALID_REQUEST"));
    }

    @Override public void close() { downloads.close(); }
}
