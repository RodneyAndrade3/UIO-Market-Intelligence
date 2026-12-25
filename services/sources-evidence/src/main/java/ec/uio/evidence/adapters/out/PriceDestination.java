package ec.uio.evidence.adapters.out;

import ec.uio.contracts.prices.v1.ApplyPricesRequest;
import ec.uio.contracts.prices.v1.PricePublicationGrpc;
import ec.uio.contracts.prices.v1.PublishedPrice;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.AppliedItem;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationRow;
import ec.uio.evidence.domain.Records.Receipt;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class PriceDestination implements Destination {
    private static final Set<String> DEFINITIVE = Set.of("INVALID_PRICE_FIELDS", "INACTIVE_ESTABLISHMENT",
            "PRICE_LIMIT", "INVALID_EVIDENCE_REVISION", "INCOMPATIBLE_UNIT");
    private final PricePublicationGrpc.PricePublicationBlockingStub prices;

    public PriceDestination(Channel channel) {
        prices = PricePublicationGrpc.newBlockingStub(channel);
    }

    @Override
    public Outcome apply(Publication command, Actor actor) {
        if (command.type() != Type.PRICE) {
            return new Pending();
        }
        var request = ApplyPricesRequest.newBuilder().setCommandId(command.commandId().toString())
                .setAccess(StudyContract.envelope(new Access(actor, command.studyId(), command.fence())));
        command.rows().forEach(row -> request.addPrices(price(row)));
        try {
            var result = prices.withDeadlineAfter(5, TimeUnit.SECONDS).applyPrices(request.build());
            var applied = result.getPricesList().stream().map(item -> new AppliedItem(
                    UUID.fromString(item.getEvidenceId()), item.getEvidenceVersion(),
                    UUID.fromString(item.getPriceId()))).toList();
            return new Applied(new Receipt(UUID.fromString(result.getCommandId()), UUID.fromString(result.getStudyId()),
                    Type.PRICE, UUID.fromString(result.getReceiptId()), Instant.parse(result.getCommittedAt()),
                    result.getPricesCount(), applied));
        } catch (StatusRuntimeException error) {
            String code = error.getStatus().getDescription();
            if (error.getStatus().getCode() == Status.Code.INVALID_ARGUMENT && code != null && DEFINITIVE.contains(code)) {
                return new Rejected(code);
            }
            return new Pending();
        } catch (IllegalArgumentException | DateTimeException malformed) {
            return new Pending();
        }
    }

    private static PublishedPrice price(PublicationRow row) {
        var item = row.evidence();
        var value = item.value().price();
        var source = row.source().details();
        var result = PublishedPrice.newBuilder().setEvidenceId(item.id().toString()).setEvidenceVersion(item.version())
                .setSourceId(item.sourceId().toString()).setSourceVersion(item.sourceVersion())
                .setPolicyVersion(row.policyVersion()).setAttribution(source.attribution())
                .setObservedOn(item.observedOn().toString()).setMethod(source.method().name())
                .setEstablishmentId(value.establishmentId().toString()).setProduct(value.product())
                .setPresentation(value.presentation()).setQuantity(value.quantity().toPlainString())
                .setUnit(value.unit()).setCurrency(value.currency()).setPromotion(value.promotion())
                .setTaxStatus(value.taxStatus().name());
        if (value.category() != null) result.setCategory(value.category());
        if (value.characteristics() != null) result.setCharacteristics(value.characteristics());
        if (value.amount() == null) result.setUnknownReason(value.unknownReason());
        else result.setAmount(value.amount().toPlainString());
        return result.build();
    }
}
