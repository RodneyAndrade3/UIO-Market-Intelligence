package ec.uio.studies.adapters.in;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.AuthorizedStudyScope;
import ec.uio.contracts.studies.v1.CreateStudyRequest;
import ec.uio.contracts.studies.v1.CreateStudyResponse;
import ec.uio.contracts.studies.v1.ListStudiesRequest;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyInput;
import ec.uio.contracts.studies.v1.StudyList;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.application.ScopeCatalog;
import ec.uio.studies.application.StudyScopeLookup;
import ec.uio.studies.application.StudyStore;
import ec.uio.studies.domain.DraftStudy;
import ec.uio.studies.domain.StudyCommand;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;

class StudyOwnerRpcTest {
    @Test
    void creationForwardsTheCompleteAreaAndRejectsPartialCoordinates() {
        var point = ec.uio.contracts.studies.v1.StudyLocation.newBuilder()
                .setLatitude(-0.2).setLongitude(-78.5).setRadiusM(750).build();
        var input = StudyInput.newBuilder().setBusinessIdea("Coffee").setObjective("Compare")
                .setGeographicReference("owner:quito").setGeographicVersion(1);
        var request = CreateStudyRequest.newBuilder().setActor(actor).setIdempotencyKey("owner-area");
        for (var incomplete : java.util.List.of(point.toBuilder().clearLatitude().build(),
                point.toBuilder().clearLongitude().build(), point.toBuilder().setRadiusM(99).build())) {
            var response = new Reply<CreateStudyResponse>();
            studies.createStudy(request.setInput(input.setLocation(incomplete)).build(), response);
            response.rejected(Status.Code.INVALID_ARGUMENT);
        }
        verifyNoInteractions(store);
        var area = new ec.uio.studies.domain.StudyLocation(-0.2, -78.5, 750);
        var command = new ec.uio.studies.domain.StudyCommand(owner, "owner-area", "Coffee", "Compare",
                "owner:quito", 1, "", correlation, area);
        var selected = catalog.resolve("owner:quito", 1, area);
        var study = new DraftStudy(UUID.randomUUID(), owner, "Draft", "Coffee", "Compare",
                selected.reference(), 1, selected.coverage(), selected.status(), false,
                "", "UNKNOWN", Instant.parse("2026-01-01T12:00:00Z"));
        when(store.create(command, selected)).thenReturn(new StudyStore.Result(study, false));
        var reply = new Reply<CreateStudyResponse>();
        studies.createStudy(request.setInput(input.setLocation(point)).build(), reply);
        assertThat(reply.success().getStudy().getSynthetic()).isFalse();
        org.mockito.Mockito.verify(store).create(command, selected);
    }

    private final UUID owner = UUID.randomUUID();
    private final UUID correlation = UUID.randomUUID();
    private final Actor actor = Actor.newBuilder().setAccountId(owner.toString()).setActive(true)
            .setVerified(true).setIssuer("https://issuer.test").addRoles("STUDY_OWNER")
            .setSubject(UUID.randomUUID().toString()).setCorrelationId(correlation.toString()).build();
    private final ScopeCatalog.Scope scope = new ScopeCatalog.Scope("synthetic:quito-pilot", 1,
            "Quito", "READY", true, -0.22, -78.51, 500, "cafeteria");
    private final StudyStore store = mock(StudyStore.class);
    private final ScopeCatalog catalog = (reference, version) -> scope;
    private final StudiesGrpcService studies = new StudiesGrpcService(new CreateStudy(catalog, store), null, store);

    private static final class Reply<T> implements StreamObserver<T> {
        private T value;
        private boolean complete;
        private Throwable failure;
        @Override public void onNext(T response) { assertThat(value).isNull(); value = response; }
        @Override public void onCompleted() { complete = true; }
        @Override public void onError(Throwable error) { failure = error; }
        T success() {
            assertThat(failure).isNull();
            assertThat(complete).isTrue();
            return value;
        }
        void rejected(Status.Code code) {
            assertThat(value).isNull();
            assertThat(complete).isFalse();
            assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(code);
        }
    }

    private DraftStudy draft(int index) {
        return new DraftStudy(UUID.randomUUID(), owner, "Draft", "Cafe " + index, "Test demand",
                scope.reference(), scope.version(), scope.coverage(), scope.status(), true,
                "Students", "PROPOSED", Instant.parse("2026-01-01T12:00:00Z"));
    }

    private Reply<StudyList> list(Actor requester, int offset) {
        var reply = new Reply<StudyList>();
        studies.listStudies(ListStudiesRequest.newBuilder().setActor(requester).setOffset(offset).build(), reply);
        return reply;
    }

    @Test
    void ownerPageUsesExtraRowOnlyAsContinuationSignal() {
        var rows = IntStream.range(0, 51).mapToObj(this::draft).toList();
        when(store.list(owner, 0)).thenReturn(rows);
        when(store.list(owner, 50)).thenReturn(rows.subList(50, 51));
        var first = list(actor, 0).success();
        assertThat(first.getHasMore()).isTrue();
        assertThat(first.getStudiesList()).extracting(item -> item.getId())
                .containsExactlyElementsOf(rows.stream().limit(50).map(row -> row.id().toString()).toList());
        var last = list(actor, 50).success();
        assertThat(last.getHasMore()).isFalse();
        assertThat(last.getStudiesList()).singleElement().satisfies(study -> {
            assertThat(study.getOwnerAccountId()).isEqualTo(actor.getAccountId());
            assertThat(study.getBusinessIdea()).isEqualTo("Cafe 50");
            assertThat(study.getGeographicReference()).isEqualTo(scope.reference());
        });
    }

    @Test
    void createReplayAndListExposeTheSameStudy() {
        var row = draft(1);
        var input = StudyInput.newBuilder().setBusinessIdea(row.businessIdea()).setObjective(row.objective())
                .setGeographicReference(scope.reference()).setGeographicVersion(scope.version())
                .setProposedAudience(row.proposedAudience());
        var command = new StudyCommand(owner, "key", row.businessIdea(), row.objective(), scope.reference(),
                scope.version(), row.proposedAudience(), correlation);
        when(store.create(command, scope)).thenReturn(new StudyStore.Result(row, true));
        when(store.list(owner, 0)).thenReturn(List.of(row));
        var reply = new Reply<CreateStudyResponse>();
        studies.createStudy(CreateStudyRequest.newBuilder().setActor(actor).setInput(input)
                .setIdempotencyKey("key").build(), reply);
        var result = reply.success();
        assertThat(result.getReplayed()).isTrue();
        assertThat(result.getStudy()).isEqualTo(list(actor, 0).success().getStudies(0));
    }

    @Test
    void invalidActorOrOffsetNeverQueriesStorage() {
        for (var invalid : List.of(actor.toBuilder().clearRoles(), actor.toBuilder().setActive(false),
                actor.toBuilder().setVerified(false))) {
            list(invalid.build(), 0).rejected(Status.Code.PERMISSION_DENIED);
            var reply = new Reply<CreateStudyResponse>();
            studies.createStudy(CreateStudyRequest.newBuilder().setActor(invalid).build(), reply);
            reply.rejected(Status.Code.PERMISSION_DENIED);
        }
        for (var invalid : List.of(actor.toBuilder().setIssuer("http://issuer.test"),
                actor.toBuilder().setIssuer("https:/missing-host"), actor.toBuilder().clearSubject(),
                actor.toBuilder().clearCorrelationId(), actor.toBuilder().clearAccountId())) {
            list(invalid.build(), 0).rejected(Status.Code.INVALID_ARGUMENT);
        }
        list(actor, -1).rejected(Status.Code.INVALID_ARGUMENT);
        verifyNoInteractions(store);
    }

    @Test
    void unavailableStorageIsNotAnEmptyList() {
        when(store.list(owner, 0)).thenThrow(new DataAccessResourceFailureException("offline"));
        list(actor, 0).rejected(Status.Code.UNAVAILABLE);
    }

    @Test
    void ownerLocationIsResolvedOnlyForTheMatchingScopeAndVersion() {
        var id = UUID.randomUUID();
        var area = new ec.uio.studies.domain.StudyLocation(-0.2, -78.5, 750);
        var access = StudyAccess.newBuilder().setActor(actor).setStudyId(id.toString()).build();
        var row = new StudyScopeLookup.StudyScope(id, owner, "Draft", 2, 4, "owner:quito", 1, false, area);
        var rpc = new StudyAuthorizationGrpcService((studyId, accountId) -> Optional.of(row), catalog);
        var grant = resolve(rpc, "05", StudyOperation.PRICE_READ, access).success();
        assertThat(grant.getSynthetic()).isFalse();
        assertThat(grant.getMaxRadiusM()).isEqualTo(750);
        assertThat(grant.getCenterLatitude()).isEqualTo(area.latitude());
        assertThat(grant.getCenterLongitude()).isEqualTo(area.longitude());
        var invalid = new StudyScopeLookup.StudyScope(id, owner, "Draft", 2, 4, "owner:quito", 1, true, area);
        var mismatch = new StudyAuthorizationGrpcService((studyId, accountId) -> Optional.of(invalid), catalog);
        resolve(mismatch, "05", StudyOperation.PRICE_READ, access).rejected(Status.Code.FAILED_PRECONDITION);
    }

    @ParameterizedTest
    @CsvSource({"05,PRICE_READ,PRICE_WRITE", "06,SUPPLIER_READ,SUPPLIER_WRITE", "07,SURVEY_READ,SURVEY_WRITE"})
    void workloadReadAndWriteRequireTheirOwnIdentityAndCurrentRevision(String service,
            StudyOperation read, StudyOperation write) {
        var id = UUID.randomUUID();
        var row = new StudyScopeLookup.StudyScope(id, owner, "Draft", 2, 4, scope.reference(), 1, true, null);
        var rpc = new StudyAuthorizationGrpcService((studyId, accountId) ->
                Optional.of(row).filter(r -> r.studyId().equals(studyId) && r.ownerId().equals(accountId)), catalog);
        var access = StudyAccess.newBuilder().setActor(actor).setStudyId(id.toString()).build();
        var revision = StudyRevision.newBuilder().setStudyVersion(2).setControlEpoch(4)
                .setScopeReference(scope.reference()).setScopeVersion(1).build();
        var current = access.toBuilder().setExpected(revision).build();
        resolve(rpc, "04", read, access).rejected(Status.Code.PERMISSION_DENIED);
        resolve(rpc, service, write, access).rejected(Status.Code.INVALID_ARGUMENT);
        var stale = access.toBuilder().setExpected(revision.toBuilder().setControlEpoch(3)).build();
        resolve(rpc, service, write, stale).rejected(Status.Code.FAILED_PRECONDITION);
        var granted = resolve(rpc, service, read, access).success();
        assertThat(granted.getRevision()).isEqualTo(revision);
        assertThat(resolve(rpc, service, write, current).success()).isEqualTo(granted);
    }

    private static Reply<AuthorizedStudyScope> resolve(StudyAuthorizationGrpcService rpc, String service,
            StudyOperation operation, StudyAccess access) {
        var reply = new Reply<AuthorizedStudyScope>();
        var request = ResolveStudyScopeRequest.newBuilder().setAccess(access).setOperation(operation).build();
        Context.current().withValue(ServiceIdentityInterceptor.IDENTITY, "spiffe://uio/ms-" + service)
                .run(() -> rpc.resolveStudyScope(request, reply));
        return reply;
    }
}
