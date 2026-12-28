package ec.uio.reports;

import com.google.protobuf.ByteString;
import ec.uio.contracts.analysis.v1.AnalysisSnapshotsGrpc;
import ec.uio.contracts.reports.v1.CreateReport;
import ec.uio.contracts.reports.v1.EditReport;
import ec.uio.contracts.reports.v1.ExpectedRevision;
import ec.uio.contracts.reports.v1.PrivatePdf;
import ec.uio.contracts.reports.v1.ReportReply;
import ec.uio.contracts.reports.v1.ReportVersion;
import ec.uio.contracts.reports.v1.ReportsGrpc;
import ec.uio.contracts.reports.v1.ReviewReport;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.reports.application.ReportRevisions.Expected;
import ec.uio.reports.application.ReportRevisions.Revision;
import ec.uio.reports.application.ReportStore;
import ec.uio.reports.domain.Report;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.Report.PrivateResourceNotFound;
import ec.uio.reports.domain.StudySnapshot;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** The actor is asserted by the authenticated MS-01 workload. MS-02 and MS-08 own all other inputs. */
final class ReportRpc extends ReportsGrpc.ReportsImplBase {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final StudyAuthorizationGrpc.StudyAuthorizationBlockingStub studies;
    private final AnalysisSnapshotsGrpc.AnalysisSnapshotsBlockingStub analysis;
    private final ReportStore store;
    private final PrivateObjects archive;
    private final Clock clock;

    ReportRpc(Channel studies, Channel analysis, ReportStore store, PrivateObjects archive, Clock clock) {
        this.studies = StudyAuthorizationGrpc.newBlockingStub(studies);
        this.analysis = AnalysisSnapshotsGrpc.newBlockingStub(analysis);
        this.store = store;
        this.archive = archive;
        this.clock = clock;
    }

    private record Scope(Actor actor, StudySnapshot snapshot, ec.uio.contracts.studies.v1.StudyRevision revision) {}

    private Scope resolve(StudyAccess access, boolean write) {
        if (write && !access.hasExpected()) throw new IllegalArgumentException("REVISION_REQUIRED");
        var identity = access.getActor();
        var actor = new Actor(UUID.fromString(identity.getAccountId()), identity.getActive(), identity.getVerified(),
                identity.getRolesList().contains("STUDY_OWNER"));
        if (!actor.active() || !actor.verified() || !actor.studyOwner()) throw new PrivateResourceNotFound();
        var scope = studies.withDeadlineAfter(2, TimeUnit.SECONDS).resolveStudyScope(
                ResolveStudyScopeRequest.newBuilder().setAccess(access)
                        .setOperation(write ? StudyOperation.REPORT_WRITE : StudyOperation.REPORT_READ).build());
        if (!scope.getStudyId().equals(access.getStudyId())
                || !scope.getOwnerAccountId().equals(identity.getAccountId())) throw new PrivateResourceNotFound();
        if (!"Draft".equals(scope.getState()) || !scope.hasRevision()
                || (access.hasExpected() && !access.getExpected().equals(scope.getRevision()))) {
            throw new IllegalStateException("STALE_STUDY_SCOPE");
        }
        var pinned = access.toBuilder().setExpected(scope.getRevision()).build();
        var reply = analysis.withDeadlineAfter(2, TimeUnit.SECONDS).getSnapshot(pinned);
        var snapshot = JSON.readValue(reply.getSnapshotJson(), StudySnapshot.class);
        var study = snapshot.study();
        Report.requireOwner(actor, study, study);
        if (!study.id().toString().equals(access.getStudyId())) throw new PrivateResourceNotFound();
        if (study.cut().studyVersion() != scope.getRevision().getStudyVersion()
                || study.cut().cutoff().isAfter(clock.instant())) throw new IllegalStateException("INVALID_CUT");
        return new Scope(actor, snapshot, scope.getRevision());
    }

    private void refresh(StudyAccess access, Scope scope, boolean write) {
        if (!scope.equals(resolve(access, write))) throw new IllegalStateException("STALE_CUT");
    }

    @Override
    public void create(CreateReport request, StreamObserver<ReportReply> observer) {
        respond(observer, () -> {
            var access = request.getAccess();
            var scope = resolve(access, true);
            return reply(store.create(scope.actor(), scope.snapshot(), () -> refresh(access, scope, true)));
        });
    }

    @Override
    public void edit(EditReport request, StreamObserver<ReportReply> observer) {
        respond(observer, () -> {
            var access = request.getAccess();
            var scope = resolve(access, true);
            if (request.getNotesCount() > 100) throw new IllegalArgumentException("NOTE_LIMIT");
            var notes = request.getNotesList().stream().map(note -> {
                if (note.getText().length() > 2048) throw new IllegalArgumentException("NOTE_LENGTH");
                return new Report.Note(StudySnapshot.Topic.valueOf(note.getTopic()), note.getText());
            }).toList();
            return reply(store.edit(scope.actor(), scope.snapshot(), UUID.fromString(request.getReportId()),
                    expected(request.getExpected()), notes, () -> refresh(access, scope, true)));
        });
    }

    @Override
    public void review(ReviewReport request, StreamObserver<ReportReply> observer) {
        respond(observer, () -> {
            var access = request.getAccess();
            var scope = resolve(access, true);
            return reply(store.review(scope.actor(), scope.snapshot(), UUID.fromString(request.getReportId()),
                    expected(request.getExpected()), request.getConfirmed(), () -> refresh(access, scope, true)));
        });
    }

    @Override
    public void last(StudyAccess access, StreamObserver<ReportReply> observer) {
        respond(observer, () -> {
            var scope = resolve(access, false);
            var latest = store.last(scope.actor(), scope.snapshot());
            refresh(access, scope, false);
            return reply(latest);
        });
    }

    @Override
    public void read(ReportVersion request, StreamObserver<ReportReply> observer) {
        respond(observer, () -> {
            var scope = resolve(request.getAccess(), false);
            var row = readRevision(request, scope);
            refresh(request.getAccess(), scope, false);
            return reply(row);
        });
    }

    private Revision readRevision(ReportVersion request, Scope scope) {
        return store.read(scope.actor(), scope.snapshot(), UUID.fromString(request.getReportId()), request.getVersion());
    }

    @Override
    public void export(ReportVersion request, StreamObserver<PrivatePdf> observer) {
        respond(observer, () -> {
            var scope = resolve(request.getAccess(), false);
            Revision revision = readRevision(request, scope);
            byte[] bytes = PrivatePdfRenderer.render(revision);
            refresh(request.getAccess(), scope, false);
            archive.save(revision, bytes);
            refresh(request.getAccess(), scope, false);
            return PrivatePdf.newBuilder().setPdf(ByteString.copyFrom(bytes)).setDigest(revision.digest()).build();
        });
    }

    private static Expected expected(ExpectedRevision revision) {
        return new Expected(UUID.fromString(revision.getRevisionId()), revision.getVersion(), revision.getDigest());
    }

    private static ReportReply reply(Revision row) {
        return ReportReply.newBuilder().setReportId(row.content().reportId().toString())
                .setCurrent(ExpectedRevision.newBuilder().setRevisionId(row.content().revisionId().toString())
                        .setVersion(row.content().version()).setDigest(row.digest()))
                .setStatus(row.status().name()).setRevisionJson(JSON.writeValueAsString(row)).build();
    }

    private static <T> void respond(StreamObserver<T> observer, Callable<T> action) {
        try {
            T result = action.call();
            observer.onNext(result);
            observer.onCompleted();
        } catch (PrivateResourceNotFound denied) {
            observer.onError(Status.NOT_FOUND.asRuntimeException());
        } catch (IllegalArgumentException invalid) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (IllegalStateException stale) {
            observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        } catch (StatusRuntimeException upstream) {
            Status mapped = switch (upstream.getStatus().getCode()) {
                case PERMISSION_DENIED, NOT_FOUND -> Status.NOT_FOUND;
                case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION;
                default -> Status.UNAVAILABLE;
            };
            observer.onError(mapped.asRuntimeException());
        } catch (Exception failure) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
