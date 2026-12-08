package ec.uio.evidence.adapters.out;

import ec.uio.contracts.geography.v1.ApplyEstablishmentsRequest;
import ec.uio.contracts.geography.v1.EstablishmentPublicationGrpc;
import ec.uio.contracts.geography.v1.PublishedEstablishment;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.AppliedItem;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.Receipt;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class EstablishmentDestination implements Destination {
    // These owner-side validations follow receipt lookup and roll back the whole batch.
    private static final Set<String> DEFINITIVE_REJECTIONS = Set.of(
            "INVALID_ESTABLISHMENT_FIELDS", "OUTSIDE_AUTHORIZED_SCOPE", "INVALID_EVIDENCE_REVISION");

    private final EstablishmentPublicationGrpc.EstablishmentPublicationBlockingStub geography;

    public EstablishmentDestination(Channel channel) {
        geography = EstablishmentPublicationGrpc.newBlockingStub(channel);
    }

    @Override
    public Outcome apply(Publication command, Actor actor) {
        if (command.type() != Type.ESTABLISHMENT) {
            // MS-05 and MS-06 have no published endpoints yet.
            return new Pending();
        }
        var request = ApplyEstablishmentsRequest.newBuilder().setCommandId(command.commandId().toString())
                .setAccess(StudyContract.envelope(new Access(actor, command.studyId(), command.fence())));
        for (var row : command.rows()) {
            var item = row.evidence();
            var value = item.value().establishment();
            var target = PublishedEstablishment.newBuilder().setEvidenceId(item.id().toString())
                    .setEvidenceVersion(item.version()).setSourceId(item.sourceId().toString())
                    .setSourceVersion(item.sourceVersion()).setName(value.name()).setActivityCode(value.activity())
                    .setObservedAt(item.observedOn().atStartOfDay().toInstant(ZoneOffset.UTC).toString())
                    .setAttribution(row.source().details().attribution());
            if (value.latitude() != null) {
                target.setLatitude(value.latitude().doubleValue()).setLongitude(value.longitude().doubleValue());
            }
            request.addEstablishments(target);
        }
        try {
            var result = geography.withDeadlineAfter(3, TimeUnit.SECONDS).applyEstablishments(request.build());
            var applied = result.getEstablishmentsList().stream().map(row -> new AppliedItem(
                    UUID.fromString(row.getEvidenceId()), row.getEvidenceVersion(),
                    UUID.fromString(row.getEstablishmentId()))).toList();
            return new Applied(new Receipt(UUID.fromString(result.getCommandId()), UUID.fromString(result.getStudyId()),
                    Type.ESTABLISHMENT, UUID.fromString(result.getReceiptId()), Instant.parse(result.getCommittedAt()),
                    result.getEstablishmentsCount(), applied));
        } catch (StatusRuntimeException error) {
            String code = error.getStatus().getDescription();
            if (error.getStatus().getCode() == Status.Code.INVALID_ARGUMENT && code != null
                    && DEFINITIVE_REJECTIONS.contains(code)) {
                return new Rejected(code);
            }
            return new Pending();
        } catch (IllegalArgumentException | java.time.DateTimeException malformed) {
            return new Pending();
        }
    }
}
