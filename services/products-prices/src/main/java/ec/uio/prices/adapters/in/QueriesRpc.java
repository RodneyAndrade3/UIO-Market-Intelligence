package ec.uio.prices.adapters.in;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import ec.uio.contracts.prices.v1.ComparePricesRequest;
import ec.uio.contracts.prices.v1.ListPricesRequest;
import ec.uio.contracts.prices.v1.PriceRepresentation;
import ec.uio.contracts.prices.v1.PricesGrpc;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyOperation;
import ec.uio.prices.adapters.out.StudyContracts;
import ec.uio.prices.application.PriceService;
import ec.uio.prices.domain.Analysis;
import ec.uio.prices.domain.Analysis.Page;
import ec.uio.prices.domain.Price;
import ec.uio.prices.domain.Revision;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.ObjectMapper;

import static ec.uio.prices.adapters.in.PriceRpc.id;

public final class QueriesRpc extends PricesGrpc.PricesImplBase {
    private final PriceService prices;
    private final StudyContracts contracts;
    private final ObjectMapper json;

    public QueriesRpc(PriceService prices, StudyContracts contracts, ObjectMapper json) {
        this.prices = prices;
        this.contracts = contracts;
        this.json = json;
    }

    private record Item(UUID priceId, UUID productId, long revision, UUID commandId, @JsonUnwrapped Price price,
                        boolean stale, boolean activeEstablishment) { }
    private record Listing(UUID studyId, LocalDate asOf, int page, int size, int total, List<Item> items) { }

    @Override
    public void listPrices(ListPricesRequest request, StreamObserver<PriceRepresentation> observer) {
        PriceRpc.reply(observer, () -> {
            var access = contracts.authorize(request.getAccess(), StudyOperation.PRICE_READ);
            var page = new Page(request.getPage(), request.getSize());
            var study = id(access.getStudyId());
            var all = visible(access, study);
            var rows = page.slice(all);
            var active = active(access, rows);
            var today = prices.today();
            var items = rows.stream().map(row -> new Item(row.priceId(), row.productId(), row.revision(),
                    row.commandId(), row.price(), row.price().stale(today), active.contains(row.price().establishmentId())))
                    .toList();
            return response(new Listing(study, today, page.page(), page.size(), all.size(), items));
        });
    }

    @Override
    public void comparePrices(ComparePricesRequest request, StreamObserver<PriceRepresentation> observer) {
        PriceRpc.reply(observer, () -> {
            var access = contracts.authorize(request.getAccess(), StudyOperation.PRICE_READ);
            var page = new Page(request.getPage(), request.getSize());
            var study = id(access.getStudyId());
            var product = id(request.getProductId());
            var rows = visible(access, study).stream().filter(row -> product.equals(row.productId())).toList();
            if (rows.isEmpty()) throw Status.NOT_FOUND.asRuntimeException();
            return response(Analysis.compare(study, rows, prices.today(), active(access, rows),
                    request.getCurrency(), request.getUnit(), page));
        });
    }

    private List<Revision> visible(StudyAccess access, UUID study) {
        var rows = prices.current(study);
        var ids = rows.stream().map(row -> row.price().sourceId()).collect(Collectors.toSet());
        var allowed = contracts.visible(access, ids);
        return rows.stream().filter(row -> allowed.contains(row.price().sourceId())).toList();
    }

    private Set<UUID> active(StudyAccess access, List<Revision> rows) {
        return contracts.active(access, rows.stream().map(row -> row.price().establishmentId())
                .collect(Collectors.toSet()));
    }

    private PriceRepresentation response(Object payload) {
        return PriceRepresentation.newBuilder().setJson(json.writeValueAsString(payload)).build();
    }
}
