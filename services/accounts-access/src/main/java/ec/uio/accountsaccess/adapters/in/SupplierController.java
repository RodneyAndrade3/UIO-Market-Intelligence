package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.suppliers.v1.GetSupplierRequest;
import ec.uio.contracts.suppliers.v1.ListSuppliersRequest;
import ec.uio.contracts.suppliers.v1.SuppliersGrpc.SuppliersBlockingStub;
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
@RequestMapping("/api/v1/studies/{studyId}/suppliers")
@ConditionalOnProperty("uio.suppliers.host")
class SupplierController extends StudyQueryController {
    private final SuppliersBlockingStub suppliers;

    SupplierController(SuppliersBlockingStub suppliers) {
        this.suppliers = suppliers;
    }

    @GetMapping
    ResponseEntity<String> list(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @RequestParam(defaultValue = "") String input,
                                @RequestParam(defaultValue = "20") int limit,
                                @RequestParam(defaultValue = "0") int offset) {
        var request = ListSuppliersRequest.newBuilder().setAccess(access(actor, studyId))
                .setInput(input).setLimit(limit).setOffset(offset).build();
        return json(suppliers.withDeadlineAfter(5, TimeUnit.SECONDS).listSuppliers(request).getJson());
    }

    @GetMapping("/{supplierId}")
    ResponseEntity<String> get(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                               @PathVariable UUID supplierId) {
        var request = GetSupplierRequest.newBuilder().setAccess(access(actor, studyId))
                .setSupplierId(supplierId.toString()).build();
        return json(suppliers.withDeadlineAfter(5, TimeUnit.SECONDS).getSupplier(request).getJson());
    }
}
