package ec.uio.suppliers.adapters.in;

import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.suppliers.v1.ApplySuppliersRequest;
import ec.uio.contracts.suppliers.v1.PublishedSupplier;
import ec.uio.contracts.suppliers.v1.SupplierPublicationGrpc;
import ec.uio.contracts.suppliers.v1.SupplierPublicationReceipt;
import ec.uio.contracts.suppliers.v1.SupplierResult;
import ec.uio.suppliers.adapters.out.StudyGate;
import ec.uio.suppliers.application.SupplierService;
import ec.uio.suppliers.domain.Offer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.UUID;

final class SupplierPublication extends SupplierPublicationGrpc.SupplierPublicationImplBase {
    private final StudyGate authority;
    private final SupplierService service;

    SupplierPublication(StudyGate authority, SupplierService service) {
        this.authority = authority;
        this.service = service;
    }

    @Override
    public void applySuppliers(ApplySuppliersRequest request, StreamObserver<SupplierPublicationReceipt> observer) {
        try {
            var access = authority.authorize(request.getAccess(), StudyOperation.SUPPLIER_WRITE);
            UUID study = RpcId.parse(access.getStudyId());
            UUID command = RpcId.parse(request.getCommandId());
            var receipt = service.apply(study, command, digest(request),
                    () -> request.getSuppliersList().stream().map(SupplierPublication::offer).toList(),
                    () -> authority.authorize(request.getAccess(), StudyOperation.SUPPLIER_WRITE));
            var result = SupplierPublicationReceipt.newBuilder().setCommandId(command.toString())
                    .setStudyId(study.toString()).setReceiptId(receipt.receiptId().toString())
                    .setCommittedAt(receipt.committedAt().toString());
            receipt.suppliers().forEach(row -> result.addSuppliers(SupplierResult.newBuilder()
                    .setEvidenceId(row.evidenceId().toString()).setEvidenceVersion(row.evidenceVersion())
                    .setSupplierId(row.supplierId().toString())));
            observer.onNext(result.build());
            observer.onCompleted();
        } catch (StatusRuntimeException error) {
            observer.onError(error);
        } catch (SupplierService.Conflict conflict) {
            observer.onError(Status.ALREADY_EXISTS.withDescription(conflict.getMessage()).asRuntimeException());
        } catch (IllegalArgumentException invalid) {
            String code = switch (String.valueOf(invalid.getMessage())) {
                case "INVALID_EVIDENCE_REVISION", "SUPPLIER_LIMIT_EXCEEDED" -> invalid.getMessage();
                default -> "INVALID_SUPPLIER_FIELDS";
            };
            observer.onError(Status.INVALID_ARGUMENT.withDescription(code).asRuntimeException());
        } catch (RuntimeException error) {
            observer.onError(Status.UNAVAILABLE.withDescription("SUPPLIERS_UNAVAILABLE").asRuntimeException());
        }
    }

    private static Offer offer(PublishedSupplier row) {
        try {
            return new Offer(RpcId.parse(row.getEvidenceId()), row.getEvidenceVersion(), RpcId.parse(row.getSourceId()),
                    row.getSourceVersion(), row.getPolicyVersion(), row.getAttribution(),
                    LocalDate.parse(row.getObservedOn()), row.getName(), row.getLocation(), row.getInput(),
                    row.getCoverage(), row.getContactReference(), row.getUnit(), decimal(row.getMinimumQuantity()),
                    row.getCurrency(), row.hasAmount() ? decimal(row.getAmount()) : null, row.getUnknownReason(),
                    row.getValidThrough().isEmpty() ? null : LocalDate.parse(row.getValidThrough()),
                    row.getDelivery(), row.getConditions(), row.getConfirmationReference());
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("Invalid date", error);
        }
    }

    private static BigDecimal decimal(String value) {
        if (!value.matches("[0-9]{1,12}(?:\\.[0-9]{1,6})?")) {
            throw new IllegalArgumentException("Invalid decimal");
        }
        return new BigDecimal(value);
    }

    private static String digest(ApplySuppliersRequest request) {
        // Correlation IDs and other transient claims change when MS-04 retries.
        var actor = request.getAccess().getActor();
        var access = request.getAccess().toBuilder().clearActor();
        access.getActorBuilder().setAccountId(actor.getAccountId());
        var command = request.toBuilder().setAccess(access).build();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(command.toByteArray()));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
