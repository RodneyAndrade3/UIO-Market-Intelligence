package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.prices.v1.ComparePricesRequest;
import ec.uio.contracts.prices.v1.ListPricesRequest;
import ec.uio.contracts.prices.v1.PricesGrpc.PricesBlockingStub;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/studies/{studyId}/prices")
@ConditionalOnProperty("uio.prices.host")
class PriceController extends StudyQueryController {
    private final PricesBlockingStub prices;

    PriceController(PricesBlockingStub prices) {
        this.prices = prices;
    }

    @GetMapping
    ResponseEntity<String> list(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "20") int size) {
        var request = ListPricesRequest.newBuilder().setAccess(access(actor, studyId))
                .setPage(page).setSize(size).build();
        return json(prices.withDeadlineAfter(5, TimeUnit.SECONDS).listPrices(request).getJson());
    }

    @GetMapping("/compare")
    ResponseEntity<String> compare(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                   @RequestParam UUID productId,
                                   @RequestParam(defaultValue = "USD") String currency,
                                   @RequestParam(defaultValue = "") String unit,
                                   @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "20") int size) {
        var request = ComparePricesRequest.newBuilder().setAccess(access(actor, studyId))
                .setProductId(productId.toString()).setCurrency(currency).setUnit(unit)
                .setPage(page).setSize(size).build();
        return json(prices.withDeadlineAfter(5, TimeUnit.SECONDS).comparePrices(request).getJson());
    }
}
