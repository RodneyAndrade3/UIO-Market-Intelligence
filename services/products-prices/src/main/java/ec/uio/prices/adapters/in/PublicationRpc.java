package ec.uio.prices.adapters.in;

import ec.uio.contracts.prices.v1.AppliedPrice;
import ec.uio.contracts.prices.v1.ApplyPricesRequest;
import ec.uio.contracts.prices.v1.PricePublicationGrpc;
import ec.uio.contracts.prices.v1.PriceReceipt;
import ec.uio.contracts.prices.v1.PublishedPrice;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.prices.adapters.out.StudyContracts;
import ec.uio.prices.application.PriceService;
import ec.uio.prices.domain.Price;
import io.grpc.stub.StreamObserver;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;

import static ec.uio.prices.adapters.in.PriceRpc.id;

public final class PublicationRpc extends PricePublicationGrpc.PricePublicationImplBase {
    private final PriceService prices;
    private final StudyContracts contracts;

    public PublicationRpc(PriceService prices, StudyContracts contracts) {
        this.prices = prices;
        this.contracts = contracts;
    }

    @Override
    public void applyPrices(ApplyPricesRequest request, StreamObserver<PriceReceipt> observer) {
        PriceRpc.reply(observer, () -> {
            var access = contracts.authorize(request.getAccess(), StudyOperation.PRICE_WRITE);
            if (request.getPricesCount() > PriceService.LIMIT) throw new IllegalArgumentException("PRICE_LIMIT");
            var receipt = prices.apply(id(access.getStudyId()), id(request.getCommandId()), digest(request),
                    request.getPricesList().stream().map(PublicationRpc::price).toList(),
                    ids -> contracts.active(access, ids), () -> contracts.authorize(access, StudyOperation.PRICE_WRITE));
            var response = PriceReceipt.newBuilder().setCommandId(receipt.commandId().toString())
                    .setStudyId(receipt.studyId().toString()).setReceiptId(receipt.receiptId().toString())
                    .setCommittedAt(receipt.committedAt().toString());
            receipt.prices().forEach(item -> response.addPrices(AppliedPrice.newBuilder()
                    .setEvidenceId(item.evidenceId().toString()).setEvidenceVersion(item.evidenceVersion())
                    .setPriceId(item.priceId().toString())));
            return response.build();
        });
    }

    private static Price price(PublishedPrice row) {
        if (!row.hasPromotion()) throw new IllegalArgumentException("INVALID_PRICE_FIELDS");
        return new Price(id(row.getEvidenceId()), row.getEvidenceVersion(), id(row.getSourceId()),
                row.getSourceVersion(), row.getPolicyVersion(), row.getAttribution(), LocalDate.parse(row.getObservedOn()),
                row.getMethod(), id(row.getEstablishmentId()), row.getProduct(), row.getCategory(),
                row.getCharacteristics(), row.getPresentation(), decimal(row.getQuantity()), row.getUnit(),
                row.getCurrency(), row.hasAmount() ? decimal(row.getAmount()) : null, row.getUnknownReason(),
                row.getPromotion(), row.getTaxStatus());
    }

    private static BigDecimal decimal(String value) {
        if (!value.matches("[0-9]{1,12}(\\.[0-9]{1,6})?")) throw new IllegalArgumentException("INVALID_PRICE_FIELDS");
        return new BigDecimal(value);
    }

    private static String digest(ApplyPricesRequest request) {
        // The study owner is checked on every attempt. Correlation IDs and role order may vary on retry.
        var payload = request.toBuilder().setAccess(request.getAccess().toBuilder().clearActor()).build();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
