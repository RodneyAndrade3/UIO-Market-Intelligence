package ec.uio.evidence.adapters.out;

import ec.uio.contracts.suppliers.v1.ApplySuppliersRequest;
import ec.uio.contracts.suppliers.v1.PublishedSupplier;
import ec.uio.contracts.suppliers.v1.SupplierPublicationGrpc;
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
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class SupplierDestination implements Destination {
    private static final Set<String> DEFINITIVE_REJECTIONS = Set.of(
            "INVALID_SUPPLIER_FIELDS", "INVALID_EVIDENCE_REVISION", "SUPPLIER_LIMIT_EXCEEDED");
    private final SupplierPublicationGrpc.SupplierPublicationBlockingStub suppliers;

    public SupplierDestination(Channel channel) {
        suppliers = SupplierPublicationGrpc.newBlockingStub(channel);
    }

    @Override
    public Outcome apply(Publication command, Actor actor) {
        if (command.type() != Type.SUPPLIER) {
            return new Pending();
        }
        // Legacy records may contain free text. Never send it as a contact reference.
        for (var row : command.rows()) {
            String contact = row.evidence().value().supplier().contactReference();
            if (contact != null && !contact.matches("contact:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                return new Rejected("INVALID_SUPPLIER_FIELDS");
            }
        }
        var request = ApplySuppliersRequest.newBuilder().setCommandId(command.commandId().toString())
                .setAccess(StudyContract.envelope(new Access(actor, command.studyId(), command.fence())));
        command.rows().forEach(row -> request.addSuppliers(published(row)));
        try {
            var result = suppliers.withDeadlineAfter(3, TimeUnit.SECONDS).applySuppliers(request.build());
            var items = result.getSuppliersList().stream().map(row -> new AppliedItem(
                    UUID.fromString(row.getEvidenceId()), row.getEvidenceVersion(),
                    UUID.fromString(row.getSupplierId()))).toList();
            return new Applied(new Receipt(UUID.fromString(result.getCommandId()), UUID.fromString(result.getStudyId()),
                    Type.SUPPLIER, UUID.fromString(result.getReceiptId()), Instant.parse(result.getCommittedAt()),
                    result.getSuppliersCount(), items));
        } catch (StatusRuntimeException error) {
            String code = error.getStatus().getDescription();
            if (error.getStatus().getCode() == Status.Code.INVALID_ARGUMENT && code != null
                    && DEFINITIVE_REJECTIONS.contains(code)) {
                return new Rejected(code);
            }
            return new Pending();
        } catch (IllegalArgumentException | DateTimeException malformed) {
            return new Pending();
        }
    }

    private static PublishedSupplier published(PublicationRow row) {
        var evidence = row.evidence();
        var value = evidence.value().supplier();
        var item = PublishedSupplier.newBuilder().setEvidenceId(evidence.id().toString())
                .setEvidenceVersion(evidence.version()).setSourceId(evidence.sourceId().toString())
                .setSourceVersion(evidence.sourceVersion()).setPolicyVersion(row.policyVersion())
                .setAttribution(row.source().details().attribution()).setObservedOn(evidence.observedOn().toString())
                .setName(value.name()).setLocation(value.location()).setInput(value.input())
                .setCoverage(value.coverage()).setContactReference(Objects.toString(value.contactReference(), ""))
                .setUnit(value.unit()).setMinimumQuantity(value.minimumQuantity().toPlainString())
                .setCurrency(value.currency()).setUnknownReason(Objects.toString(value.unknownReason(), ""))
                .setValidThrough(Objects.toString(value.validThrough(), ""))
                .setDelivery(Objects.toString(value.delivery(), "")).setConditions(Objects.toString(value.conditions(), ""))
                .setConfirmationReference(Objects.toString(value.confirmationReference(), ""));
        if (value.amount() != null) {
            item.setAmount(value.amount().toPlainString());
        }
        return item.build();
    }
}
