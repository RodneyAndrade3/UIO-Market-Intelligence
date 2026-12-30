package ec.uio.evidence;

import ec.uio.contracts.prices.v1.ApplyPricesRequest;
import ec.uio.contracts.prices.v1.PricePublicationGrpc;
import ec.uio.contracts.prices.v1.PriceReceipt;
import ec.uio.contracts.suppliers.v1.ApplySuppliersRequest;
import ec.uio.contracts.suppliers.v1.SupplierPublicationGrpc;
import ec.uio.contracts.suppliers.v1.SupplierPublicationReceipt;
import ec.uio.evidence.adapters.out.PriceDestination;
import ec.uio.evidence.adapters.out.SupplierDestination;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.StudyAuthorization.Actor;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.EvidenceValue.Price;
import ec.uio.evidence.domain.EvidenceValue.Supplier;
import ec.uio.evidence.domain.EvidenceValue.TaxStatus;
import ec.uio.evidence.domain.Records.Evidence;
import ec.uio.evidence.domain.Records.Fence;
import ec.uio.evidence.domain.Records.Method;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationRow;
import ec.uio.evidence.domain.Records.Review;
import ec.uio.evidence.domain.Records.Rights;
import ec.uio.evidence.domain.Records.Source;
import ec.uio.evidence.domain.Records.SourceDetails;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class PublicationDestinationTest {
    private final Actor actor = new Actor(randomUUID(), "https://synthetic.invalid", randomUUID(),
            Set.of("STUDY_OWNER"), "synthetic-correlation");
    private final Publication price = command(new EvidenceValue(null, new Price("Coffee", "Cup", BigDecimal.ONE,
            "unit", "USD", BigDecimal.ZERO, null, randomUUID(), true, TaxStatus.INCLUDED, "Drinks", "Decaf"), null));
    private final Publication supplier = command(new EvidenceValue(null, null, new Supplier("Synthetic", "Beans",
            "Quito", "Center", null, "kg", BigDecimal.ONE, "USD", null, "Quote needed", null, null, null)));
    private Server server;
    private ManagedChannel channel;
    private PriceDestination prices;
    private SupplierDestination suppliers;
    private volatile Status failure;
    private volatile ApplyPricesRequest priceRequest;
    private volatile ApplySuppliersRequest supplierRequest;

    @BeforeEach
    void startOwners() throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new PricePublicationGrpc.PricePublicationImplBase() {
                    @Override
                    public void applyPrices(ApplyPricesRequest request, StreamObserver<PriceReceipt> reply) {
                        priceRequest = request;
                        respond(reply, PriceReceipt.getDefaultInstance());
                    }
                })
                .addService(new SupplierPublicationGrpc.SupplierPublicationImplBase() {
                    @Override
                    public void applySuppliers(ApplySuppliersRequest request,
                                               StreamObserver<SupplierPublicationReceipt> reply) {
                        supplierRequest = request;
                        respond(reply, SupplierPublicationReceipt.getDefaultInstance());
                    }
                }).build().start();
        channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        prices = new PriceDestination(channel);
        suppliers = new SupplierDestination(channel);
    }

    @AfterEach
    void stopOwners() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    void misroutedCommandsNeverReachTheOtherOwner() {
        assertInstanceOf(Destination.Pending.class, prices.apply(supplier, actor));
        assertInstanceOf(Destination.Pending.class, suppliers.apply(price, actor));
        assertNull(priceRequest);
        assertNull(supplierRequest);
    }

    @Test
    void aRejectionMustComeFromTheCorrectOwnerWithAnExplicitValidationCode() {
        failure = Status.INVALID_ARGUMENT.withDescription("PRICE_LIMIT");
        assertEquals(new Destination.Rejected("PRICE_LIMIT"), prices.apply(price, actor));
        assertInstanceOf(Destination.Pending.class, suppliers.apply(supplier, actor));
        failure = Status.INVALID_ARGUMENT.withDescription("SUPPLIER_LIMIT_EXCEEDED");
        assertEquals(new Destination.Rejected("SUPPLIER_LIMIT_EXCEEDED"), suppliers.apply(supplier, actor));
        assertInstanceOf(Destination.Pending.class, prices.apply(price, actor));
    }

    @Test
    void ambiguousFailuresAndIncompleteReceiptsKeepTheSameCommandPending() {
        failure = Status.UNAVAILABLE.withDescription("INVALID_EVIDENCE_REVISION");
        assertBothPending();
        var firstPrice = priceRequest;
        var firstSupplier = supplierRequest;
        failure = Status.INVALID_ARGUMENT;
        assertBothPending();
        failure = null;
        assertBothPending();
        assertEquals(firstPrice, priceRequest);
        assertEquals(firstSupplier, supplierRequest);
        var published = priceRequest.getPrices(0);
        assertEquals("0", published.getAmount());
        assertFalse(published.hasUnknownReason());
        assertEquals("Drinks", published.getCategory());
        assertEquals("Decaf", published.getCharacteristics());
        assertFalse(supplierRequest.getSuppliers(0).hasAmount());
        assertEquals("Quote needed", supplierRequest.getSuppliers(0).getUnknownReason());
    }

    private void assertBothPending() {
        assertInstanceOf(Destination.Pending.class, prices.apply(price, actor));
        assertInstanceOf(Destination.Pending.class, suppliers.apply(supplier, actor));
    }

    private <T> void respond(StreamObserver<T> reply, T incompleteReceipt) {
        if (failure != null) {
            reply.onError(failure.asRuntimeException());
            return;
        }
        reply.onNext(incompleteReceipt);
        reply.onCompleted();
    }

    private Publication command(EvidenceValue value) {
        var study = randomUUID();
        var now = Instant.parse("2026-12-06T12:00:00Z");
        var observed = LocalDate.parse("2026-12-06");
        var source = new Source(randomUUID(), study, 3, new SourceDetails("synthetic://receipt", Method.MANUAL,
                "Quito", "Synthetic", "Synthetic owner", observed, observed),
                new Rights(true, true, true, false, "synthetic", null, false), actor.accountId(), now);
        var item = new Evidence(randomUUID(), study, source.id(), source.version(), null, 2, Review.VERIFIED, value,
                observed, actor.accountId(), now, "Verified");
        return new Publication(randomUUID(), study, item.id(), value.type(), new Fence(5, 2, "synthetic-scope", 1),
                actor.accountId(), now, List.of(new PublicationRow(item, source, 4)), null, null);
    }
}
