package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.contracts.prices.v1.ComparePricesRequest;
import ec.uio.contracts.prices.v1.ListPricesRequest;
import ec.uio.contracts.prices.v1.PriceRepresentation;
import ec.uio.contracts.prices.v1.PricesGrpc.PricesBlockingStub;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.suppliers.v1.GetSupplierRequest;
import ec.uio.contracts.suppliers.v1.ListSuppliersRequest;
import ec.uio.contracts.suppliers.v1.SupplierRepresentation;
import ec.uio.contracts.suppliers.v1.SuppliersGrpc.SuppliersBlockingStub;
import io.grpc.Status;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StudyQueryControllerTest {
    private final UUID study = UUID.randomUUID();
    private final Account actor = new Account(UUID.randomUUID(),
            new ExternalIdentity("https://issuer.example.test", UUID.randomUUID()),
            true, true, Set.of(Account.Role.STUDY_OWNER));

    private void assertOwnerScope(StudyAccess access) {
        assertThat(access.getStudyId()).isEqualTo(study.toString());
        assertThat(access.hasExpected()).isFalse();
        var principal = access.getActor();
        assertThat(principal.getAccountId()).isEqualTo(actor.id().toString());
        assertThat(principal.getSubject()).isEqualTo(actor.identity().subject().toString());
        assertThat(principal.getIssuer()).isEqualTo(actor.identity().issuer());
        assertThat(principal.getRolesList()).containsExactly("STUDY_OWNER");
        assertThat(principal.getActive()).isTrue();
        assertThat(principal.getVerified()).isTrue();
        assertThat(principal.getCorrelationId()).isNotBlank();
    }

    @Test void pricesPreservePaginationAndComparisonUnits() {
        var client = mock(PricesBlockingStub.class);
        when(client.withDeadlineAfter(5, TimeUnit.SECONDS)).thenReturn(client);
        var reply = PriceRepresentation.newBuilder().setJson("{\"price\":null}").build();
        when(client.listPrices(any())).thenReturn(reply);
        when(client.comparePrices(any())).thenReturn(reply);
        var prices = new PriceController(client);
        var response = prices.list(actor, study, 2, 25);
        var listing = ArgumentCaptor.forClass(ListPricesRequest.class);
        verify(client).listPrices(listing.capture());
        assertOwnerScope(listing.getValue().getAccess());
        assertThat(listing.getValue().getPage()).isEqualTo(2);
        assertThat(listing.getValue().getSize()).isEqualTo(25);
        assertThat(response.getBody()).isEqualTo(reply.getJson());
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");

        var product = UUID.randomUUID();
        var result = prices.compare(actor, study, product, "USD", "kg", 1, 10);
        var comparison = ArgumentCaptor.forClass(ComparePricesRequest.class);
        verify(client).comparePrices(comparison.capture());
        var request = comparison.getValue();
        assertOwnerScope(request.getAccess());
        assertThat(request.getProductId()).isEqualTo(product.toString());
        assertThat(request.getCurrency()).isEqualTo("USD");
        assertThat(request.getUnit()).isEqualTo("kg");
        assertThat(request.getPage()).isEqualTo(1);
        assertThat(request.getSize()).isEqualTo(10);
        assertThat(result.getBody()).isEqualTo(reply.getJson());
    }

    @Test void supplierSearchAndDetailUseTheSameStudyScope() {
        var client = mock(SuppliersBlockingStub.class);
        when(client.withDeadlineAfter(5, TimeUnit.SECONDS)).thenReturn(client);
        var reply = SupplierRepresentation.newBuilder().setJson("{\"input\":\"café\"}").build();
        when(client.listSuppliers(any())).thenReturn(reply);
        when(client.getSupplier(any())).thenReturn(reply);
        var suppliers = new SupplierController(client);
        assertThat(suppliers.list(actor, study, "café", 10, 30).getBody()).isEqualTo(reply.getJson());
        var listing = ArgumentCaptor.forClass(ListSuppliersRequest.class);
        verify(client).listSuppliers(listing.capture());
        var search = listing.getValue();
        assertOwnerScope(search.getAccess());
        assertThat(search.getInput()).isEqualTo("café");
        assertThat(search.getLimit()).isEqualTo(10);
        assertThat(search.getOffset()).isEqualTo(30);

        var supplier = UUID.randomUUID();
        var response = suppliers.get(actor, study, supplier);
        var detail = ArgumentCaptor.forClass(GetSupplierRequest.class);
        verify(client).getSupplier(detail.capture());
        assertOwnerScope(detail.getValue().getAccess());
        assertThat(detail.getValue().getSupplierId()).isEqualTo(supplier.toString());
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(reply.getJson());
    }

    @ParameterizedTest
    @CsvSource({
            "INVALID_ARGUMENT, 400, INVALID_REQUEST", "PERMISSION_DENIED, 403, STUDY_OWNER_REQUIRED",
            "NOT_FOUND, 404, PRIVATE_RESOURCE_NOT_FOUND", "FAILED_PRECONDITION, 409, CONFLICT",
            "ALREADY_EXISTS, 409, CONFLICT", "RESOURCE_EXHAUSTED, 429, QUERY_LIMIT",
            "DEADLINE_EXCEEDED, 504, QUERY_TIMEOUT", "UNAVAILABLE, 503, QUERY_UNAVAILABLE",
            "INTERNAL, 502, QUERY_FAILURE"})
    void queryErrorsExposeOnlyPublicCodes(Status.Code status, int expected, String code) {
        var controller = new PriceController(mock(PricesBlockingStub.class));
        var failure = Status.fromCode(status).withDescription("private diagnostic").asRuntimeException();
        var response = controller.grpcError(failure);
        assertThat(response.getStatusCode().value()).isEqualTo(expected);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(Map.of("code", code));
    }
}
