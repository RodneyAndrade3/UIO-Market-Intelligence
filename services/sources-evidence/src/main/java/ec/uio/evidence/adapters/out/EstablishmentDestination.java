package ec.uio.evidence.adapters.out;

import ec.uio.contracts.geography.v1.ApplyEstablishmentsRequest;
import ec.uio.contracts.geography.v1.EstablishmentPublicationGrpc;
import ec.uio.contracts.geography.v1.PublishedEstablishment;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.AppliedItem;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.Receipt;
import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class EstablishmentDestination implements Destination {
    private final EstablishmentPublicationGrpc.EstablishmentPublicationBlockingStub geography;

    public EstablishmentDestination(Channel channel) {
        geography = EstablishmentPublicationGrpc.newBlockingStub(channel);
    }

    @Override
    public Optional<Receipt> apply(Publication command, Actor actor) {
        if (command.type() != Type.ESTABLISHMENT) {
            // MS-05 and MS-06 have no published endpoints yet.
            return Optional.empty();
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
            return Optional.of(new Receipt(UUID.fromString(result.getCommandId()), UUID.fromString(result.getStudyId()),
                    Type.ESTABLISHMENT, UUID.fromString(result.getReceiptId()), Instant.parse(result.getCommittedAt()),
                    result.getEstablishmentsCount(), applied));
        } catch (StatusRuntimeException error) {
            return switch (error.getStatus().getCode()) {
                case UNAVAILABLE, DEADLINE_EXCEEDED, CANCELLED, UNIMPLEMENTED -> Optional.empty();
                case PERMISSION_DENIED, NOT_FOUND -> throw EvidenceProblem.hidden();
                default -> throw EvidenceProblem.conflict("Establishment publication was not confirmed");
            };
        } catch (IllegalArgumentException | java.time.DateTimeException malformed) {
            throw EvidenceProblem.conflict("Destination receipt was malformed");
        }
    }
}
