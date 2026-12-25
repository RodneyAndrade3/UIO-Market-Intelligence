package ec.uio.suppliers.adapters.in;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.contracts.suppliers.v1.GetSupplierRequest;
import ec.uio.contracts.suppliers.v1.ListSuppliersRequest;
import ec.uio.contracts.suppliers.v1.SupplierRepresentation;
import ec.uio.contracts.suppliers.v1.SuppliersGrpc;
import ec.uio.suppliers.adapters.out.StudyGate;
import ec.uio.suppliers.application.SupplierService;
import ec.uio.suppliers.domain.Catalog;
import ec.uio.suppliers.domain.Offer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.ObjectMapper;

final class SupplierQueries extends SuppliersGrpc.SuppliersImplBase {
    private final StudyGate authority;
    private final SupplierService service;
    private final ObjectMapper json;

    SupplierQueries(StudyGate authority, SupplierService service, ObjectMapper json) {
        this.authority = authority;
        this.service = service;
        this.json = json;
    }

    record Quote(@JsonUnwrapped Offer offer, Offer.Kind kind, Offer.Verification verification, boolean expired) { }
    record Business(UUID supplierId, String name, String location, List<Quote> quotes) { }

    @Override
    public void listSuppliers(ListSuppliersRequest request, StreamObserver<SupplierRepresentation> observer) {
        respond(observer, () -> {
            var access = authority.authorize(request.getAccess(), StudyOperation.SUPPLIER_READ);
            UUID study = RpcId.parse(access.getStudyId());
            var page = service.list(study, request.getInput(), request.hasLimit() ? request.getLimit() : 20,
                    request.getOffset(), ids -> authority.visible(access, ids));
            LocalDate today = service.today();
            var businesses = page.suppliers().stream().map(row -> new Business(row.supplierId(), row.name(),
                    row.location(), quotes(row.quotes(), today))).toList();
            return Map.of("studyId", study, "total", page.total(), "limit", page.limit(), "offset", page.offset(),
                    "suppliers", businesses, "comparisons", page.comparisons());
        });
    }

    @Override
    public void getSupplier(GetSupplierRequest request, StreamObserver<SupplierRepresentation> observer) {
        respond(observer, () -> {
            var access = authority.authorize(request.getAccess(), StudyOperation.SUPPLIER_READ);
            UUID study = RpcId.parse(access.getStudyId());
            UUID supplier = RpcId.parse(request.getSupplierId());
            var history = service.history(study, supplier, ids -> authority.visible(access, ids));
            if (history.isEmpty()) throw Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND")
                    .asRuntimeException();
            var latest = new LinkedHashMap<UUID, Offer>();
            history.forEach(offer -> latest.putIfAbsent(offer.evidenceId(), offer));
            var row = Catalog.supplier(supplier, List.copyOf(latest.values()));
            LocalDate today = service.today();
            return Map.of("studyId", study, "supplierId", supplier, "name", row.name(), "location", row.location(),
                    "quotes", quotes(row.quotes(), today), "history", quotes(history, today));
        });
    }

    private static List<Quote> quotes(List<Offer> offers, LocalDate today) {
        return offers.stream().map(offer -> new Quote(offer, offer.kind(), offer.verification(today),
                offer.expired(today))).toList();
    }

    private void respond(StreamObserver<SupplierRepresentation> observer, Supplier<Object> query) {
        try {
            observer.onNext(SupplierRepresentation.newBuilder().setJson(json.writeValueAsString(query.get())).build());
            observer.onCompleted();
        } catch (StatusRuntimeException error) {
            observer.onError(error);
        } catch (IllegalArgumentException invalid) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription("INVALID_SUPPLIER_QUERY").asRuntimeException());
        } catch (RuntimeException error) {
            observer.onError(Status.UNAVAILABLE.withDescription("SUPPLIERS_UNAVAILABLE").asRuntimeException());
        }
    }
}
