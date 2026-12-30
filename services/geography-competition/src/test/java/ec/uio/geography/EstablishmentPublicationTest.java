package ec.uio.geography;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ec.uio.contracts.geography.v1.ApplyEstablishmentsRequest;
import ec.uio.contracts.geography.v1.EstablishmentPublicationGrpc;
import ec.uio.contracts.geography.v1.PublishedEstablishment;
import ec.uio.contracts.geography.v1.EstablishmentLookupGrpc;
import ec.uio.contracts.geography.v1.ValidateEstablishmentsRequest;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.studies.v1.StudyRevision;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("publication")
class EstablishmentPublicationTest {
    @Test
    void publicationRequiresTrustedEvidenceWorkloadAndCommitsAtomicReplay() throws Exception {
        var access = access();
        var evidence = UUID.randomUUID().toString();
        var record = PublishedEstablishment.newBuilder().setEvidenceId(evidence).setEvidenceVersion(1)
                .setSourceId(UUID.randomUUID().toString()).setSourceVersion(1).setName("Verified synthetic establishment")
                .setActivityCode("cafeteria").setObservedAt("2026-01-01T12:00:00Z").setAttribution("Synthetic owner")
                .build();
        var request = ApplyEstablishmentsRequest.newBuilder().setAccess(access)
                .setCommandId(UUID.randomUUID().toString()).addEstablishments(record).build();
        var evidenceChannel = channel("evidence", "GEO_TEST_PORT");
        var pricesChannel = channel("prices", "GEO_TEST_PORT");
        var accountsChannel = channel("accounts", "GEO_TEST_PORT");
        var studiesChannel = channel("evidence", "GEO_TEST_STUDIES_PORT");
        var priceScopeChannel = channel("prices", "GEO_TEST_STUDIES_PORT");
        var unauthorizedStudiesChannel = channel("other", "GEO_TEST_STUDIES_PORT");
        try {
            var studyAuthorization = StudyAuthorizationGrpc.newBlockingStub(studiesChannel).withDeadlineAfter(10, TimeUnit.SECONDS);
            var resolution = ResolveStudyScopeRequest.newBuilder().setAccess(access).setOperation(StudyOperation.EVIDENCE_WRITE).build();
            var authorizedScope = studyAuthorization.resolveStudyScope(resolution);
            var priceScopes = StudyAuthorizationGrpc.newBlockingStub(priceScopeChannel)
                    .withDeadlineAfter(10, TimeUnit.SECONDS);
            var priceWrite = resolution.toBuilder().setOperation(StudyOperation.PRICE_WRITE).build();
            assertThat(priceScopes.resolveStudyScope(priceWrite)).isEqualTo(authorizedScope);
            assertThat(priceScopes.resolveStudyScope(priceWrite.toBuilder().setOperation(StudyOperation.PRICE_READ)
                    .setAccess(access.toBuilder().clearExpected()).build())).isEqualTo(authorizedScope);
            assertThatThrownBy(() -> priceScopes.resolveStudyScope(priceWrite.toBuilder()
                    .setAccess(access.toBuilder().clearExpected()).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
            assertThatThrownBy(() -> studyAuthorization.resolveStudyScope(priceWrite))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
            assertThat(authorizedScope.getRevision()).isEqualTo(access.getExpected());
            assertThat(authorizedScope.getMaxRadiusM()).isEqualTo(500);
            assertThat(authorizedScope.getActivityCode()).isEqualTo("cafeteria");
            assertThatThrownBy(() -> studyAuthorization.resolveStudyScope(resolution.toBuilder()
                    .setOperation(StudyOperation.GEOGRAPHIC_WRITE).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
            assertThatThrownBy(() -> StudyAuthorizationGrpc.newBlockingStub(unauthorizedStudiesChannel)
                    .withDeadlineAfter(10, TimeUnit.SECONDS).resolveStudyScope(resolution))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));

            var publisher = EstablishmentPublicationGrpc.newBlockingStub(evidenceChannel).withDeadlineAfter(12, TimeUnit.SECONDS);
            var facade = EstablishmentPublicationGrpc.newBlockingStub(accountsChannel).withDeadlineAfter(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> facade.applyEstablishments(request))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
            assertThatThrownBy(() -> publisher.applyEstablishments(request.toBuilder()
                    .setAccess(access.toBuilder().setStudyId(required("GEO_TEST_FOREIGN_STUDY"))).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));

            var outsideScope = request.toBuilder().setCommandId(UUID.randomUUID().toString())
                    .setEstablishments(0, record.toBuilder().setLatitude(-0.2252).setLongitude(-78.5123)).build();
            assertThatThrownBy(() -> publisher.applyEstablishments(outsideScope))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error -> {
                        assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
                        assertThat(error.getStatus().getDescription()).isEqualTo("OUTSIDE_AUTHORIZED_SCOPE");
                    });

            var receipt = publisher.applyEstablishments(request);
            assertThat(receipt.getCommandId()).isEqualTo(request.getCommandId());
            assertThat(receipt.getStudyId()).isEqualTo(access.getStudyId());
            assertThat(receipt.getEstablishmentsList()).singleElement().satisfies(item -> {
                assertThat(item.getEvidenceId()).isEqualTo(evidence);
                assertThat(item.getEstablishmentId()).isNotBlank();
            });
            assertThat(publisher.applyEstablishments(request)).isEqualTo(receipt);
            var active = receipt.getEstablishments(0).getEstablishmentId();
            var lookup = ValidateEstablishmentsRequest.newBuilder().setAccess(access)
                    .addEstablishmentIds(active).addEstablishmentIds(UUID.randomUUID().toString()).build();
            assertThat(EstablishmentLookupGrpc.newBlockingStub(pricesChannel).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .validateEstablishments(lookup).getActiveIdsList()).containsExactly(active);
            var priceLookup = EstablishmentLookupGrpc.newBlockingStub(pricesChannel);
            assertThatThrownBy(() -> priceLookup.withDeadlineAfter(5, TimeUnit.SECONDS)
                    .validateEstablishments(lookup.toBuilder().setAccess(access.toBuilder()
                            .setStudyId(required("GEO_TEST_FOREIGN_STUDY"))).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND));
            assertThatThrownBy(() -> priceLookup.withDeadlineAfter(5, TimeUnit.SECONDS)
                    .validateEstablishments(lookup.toBuilder().clearEstablishmentIds().build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
            assertThatThrownBy(() -> EstablishmentLookupGrpc.newBlockingStub(evidenceChannel)
                    .withDeadlineAfter(5, TimeUnit.SECONDS).validateEstablishments(lookup))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
            assertThatThrownBy(() -> publisher.applyEstablishments(request.toBuilder()
                    .setEstablishments(0, record.toBuilder().setName("Conflicting payload")).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS));
            assertThatThrownBy(() -> publisher.applyEstablishments(request.toBuilder().setCommandId(UUID.randomUUID().toString())
                    .setEstablishments(0, record.toBuilder().setEvidenceId(UUID.randomUUID().toString()))
                    .addEstablishments(record.toBuilder().setEvidenceId(UUID.randomUUID().toString()).setActivityCode("invalid")).build()))
                    .isInstanceOfSatisfying(StatusRuntimeException.class, error ->
                            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        } finally {
            studiesChannel.shutdownNow();
            priceScopeChannel.shutdownNow();
            unauthorizedStudiesChannel.shutdownNow();
            evidenceChannel.shutdownNow();
            pricesChannel.shutdownNow();
            accountsChannel.shutdownNow();
        }
    }

    private static StudyAccess access() {
        return StudyAccess.newBuilder().setStudyId(required("GEO_TEST_STUDY")).setExpected(StudyRevision.newBuilder()
                .setStudyVersion(1).setControlEpoch(1).setScopeReference("synthetic:quito-pilot").setScopeVersion(1))
                .setActor(Actor.newBuilder().setAccountId(required("GEO_TEST_ACTOR")).setSubject(required("GEO_TEST_SUBJECT"))
                        .setIssuer(required("GEO_TEST_ISSUER")).setCorrelationId(UUID.randomUUID().toString())
                        .setVerified(true).setActive(true).addRoles("STUDY_OWNER")).build();
    }

    private static ManagedChannel channel(String identity, String port) throws Exception {
        var tls = Path.of(required("GEO_TEST_TLS"));
        return NettyChannelBuilder.forAddress("localhost", Integer.parseInt(required(port)))
                .sslContext(GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile())
                        .keyManager(tls.resolve(identity + ".crt").toFile(), tls.resolve(identity + ".key").toFile()).build()).build();
    }

    private static String required(String variable) {
        var value = System.getenv(variable);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing acceptance setting " + variable);
        return value;
    }
}
