package ec.uio.geography.adapters.in;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ec.uio.contracts.geography.v1.GeographyRepresentation;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsReply;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsRequest;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.geography.application.GeographyStore;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.domain.Geography.Decision;
import ec.uio.geography.domain.Geography.Establishment;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Scope;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class EstablishmentQueriesTest {
    private final UUID study = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final Scope scope = new Scope(study, owner, "Draft", null, new Point(-0.22, -78.51),
            500, "cafeteria", "Quito", true);
    private final StudyAccess access = StudyAccess.newBuilder().setStudyId(study.toString())
            .setActor(Actor.newBuilder().setAccountId(owner.toString()).setSubject(UUID.randomUUID().toString())
                    .setActive(true).setVerified(true).addRoles("STUDY_OWNER")).build();
    private final GeographyStore store = mock(GeographyStore.class);
    private final GeographyUseCases queries = new GeographyUseCases((input, write) -> {
        assertThat(input.studyId()).isEqualTo(study);
        assertThat(input.actor().accountId()).isEqualTo(owner);
        assertThat(write).isFalse();
        return scope;
    }, store, null, null, null);
    private final EstablishmentLookupService lookup = new EstablishmentLookupService(queries);

    @ParameterizedTest
    @ValueSource(ints = {0, 1001})
    void outOfRangeBatchIsRejectedBeforeReadingStorage(int size) {
        var request = ValidateEstablishmentsRequest.newBuilder().setAccess(access)
                .addAllEstablishmentIds(Collections.nCopies(size, UUID.randomUUID().toString())).build();
        var response = new Reply<ValidateEstablishmentsReply>();
        lookup.validateEstablishments(request, response);
        assertThat(response.status.getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(response.status.getDescription()).isEqualTo("INVALID_BATCH_SIZE");
        assertThat(response.value).isNull();
        verifyNoInteractions(store);
    }

    @Test
    void maximumBatchIsDeduplicatedAndOnlyActiveMatchesAreReturned() {
        var active = UUID.randomUUID();
        var inactive = UUID.randomUUID();
        when(store.activeEstablishments(scope, List.of(active, inactive))).thenReturn(List.of(active));
        var request = ValidateEstablishmentsRequest.newBuilder().setAccess(access)
                .addAllEstablishmentIds(Collections.nCopies(999, active.toString()))
                .addEstablishmentIds(inactive.toString()).build();
        var response = new Reply<ValidateEstablishmentsReply>();
        lookup.validateEstablishments(request, response);
        assertThat(response.status).isEqualTo(Status.OK);
        assertThat(response.value.getActiveIdsList()).containsExactly(active.toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101})
    void listingReturnsAtMostOneHundredAndMarksOverflow(int count) {
        var rows = IntStream.range(0, count).mapToObj(i -> new Establishment(UUID.randomUUID(), study, 1,
                "Cafe " + i, scope.activityCode(), scope.center(), "MANUAL", "test", "Owner", Instant.EPOCH,
                Decision.PENDING, null, null, null)).toList();
        when(store.latest(study, scope.activityCode())).thenReturn(rows);
        var json = new JsonMapper();
        var response = new Reply<GeographyRepresentation>();
        new GeographyGrpcService(queries, json).listEstablishments(access, response);
        assertThat(response.status).isEqualTo(Status.OK);
        var result = json.readValue(response.value.getJson(), GeographyUseCases.Locations.class);
        assertThat(result.items()).isEqualTo(rows.subList(0, 100));
        assertThat(result.truncated()).isEqualTo(count == 101);
    }

    private static final class Reply<T> implements StreamObserver<T> {
        private T value;
        private Status status;
        @Override public void onNext(T result) { value = result; }
        @Override public void onCompleted() { status = Status.OK; }
        @Override public void onError(Throwable error) { status = Status.fromThrowable(error); }
    }
}
