package ec.uio.accountsaccess.adapters.in;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ec.uio.accountsaccess.adapters.out.AuditGrants;
import ec.uio.accountsaccess.adapters.out.AuditGrants.Permission;
import ec.uio.accountsaccess.adapters.out.AuditTarget;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.contracts.audit.v1.AuditRetentionGrpc.AuditRetentionBlockingStub;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import io.grpc.Status;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class AuditControllerTest {
    private final Account account = new Account(UUID.randomUUID(), new ExternalIdentity("issuer", UUID.randomUUID()),
            true, true, Set.of(Account.Role.ADMIN, Account.Role.STUDY_OWNER));
    private final UUID id = UUID.randomUUID();
    private final Permission allowed = new Permission(id, "STUDY", UUID.randomUUID(), Instant.now().plusSeconds(300), AuditTarget.LOCAL);
    private final AuditGrants grants = mock(AuditGrants.class);
    private final AuditRetentionBlockingStub reader = mock(AuditRetentionBlockingStub.class);
    private final AuditController controller = new AuditController(grants, reader);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final Fact fact = Fact.newBuilder().setEventId(id.toString()).setActorId(UUID.randomUUID().toString())
            .setResourceKind(allowed.kind()).setResourceId(allowed.resource().toString()).setAction("CREATE")
            .setOccurredAt(Instant.now().toString()).setEnvironment("LOCAL").setResult("SUCCESS")
            .setCorrelationId(UUID.randomUUID().toString()).build();

    private void grant() {
        when(grants.lookup(account, id)).thenReturn(Optional.of(allowed));
        doReturn(reader).when(reader).withDeadlineAfter(3, TimeUnit.SECONDS);
    }

    @Test void rolesAndCallerSuppliedGrantsAreInsufficient() {
        assertThat(controller.available(account, request).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.event(account, id.toString(), request).getStatusCode().value()).isEqualTo(404);
        request.setQueryString("audit_read=true");
        when(grants.lookup(account, id)).thenReturn(Optional.of(allowed));
        assertThat(controller.event(account, id.toString(), request).getStatusCode().value()).isEqualTo(404);
        verifyNoInteractions(reader);
    }

    @Test void qaReadsNeverReturnLocalFacts() {
        var qa = new Permission(id, allowed.kind(), allowed.resource(), allowed.until(), AuditTarget.QA);
        when(grants.lookup(account, id)).thenReturn(Optional.of(qa));
        doReturn(reader).when(reader).withDeadlineAfter(3, TimeUnit.SECONDS);
        when(reader.read(any())).thenReturn(fact);
        assertThat(controller.event(account, id.toString(), request).getStatusCode().value()).isEqualTo(404);
        when(reader.read(any())).thenAnswer(call -> {
            Grant input = call.getArgument(0);
            assertThat(input.getEnvironment()).isEqualTo("QA");
            return fact.toBuilder().setEnvironment("QA").build();
        });
        var result = controller.event(account, id.toString(), request);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(((java.util.Map<?, ?>) result.getBody()).get("environment")).isEqualTo("QA");
    }

    @Test void exactGrantHasShortLifetimeAndResponseContainsOnlyTypedMetadata() {
        grant();
        when(reader.read(any())).thenAnswer(call -> {
            Grant input = call.getArgument(0);
            assertThat(input.getEventId()).isEqualTo(id.toString());
            assertThat(input.getReaderId()).isEqualTo(account.id().toString());
            assertThat(input.getResourceId()).isEqualTo(allowed.resource().toString());
            assertThat(input.getEnvironment()).isEqualTo("LOCAL");
            assertThat(input.getAuditRead() && input.getActive() && input.getVerified()).isTrue();
            assertThat(Instant.parse(input.getValidUntil())).isEqualTo(Instant.parse(input.getValidFrom()).plusSeconds(30));
            return fact;
        });
        var response = controller.event(account, id.toString(), request);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat((java.util.Map<?, ?>) response.getBody()).hasSize(9);
    }

    @Test void revocationDuringRemoteReadSuppressesTheResult() {
        grant();
        when(reader.read(any())).thenAnswer(call -> {
            when(grants.lookup(account, id)).thenReturn(Optional.empty());
            return fact;
        });
        assertThat(controller.event(account, id.toString(), request).getStatusCode().value()).isEqualTo(404);
    }

    @Test void mismatchedFactsAndUntrustedFieldsAreNeverReturned() {
        grant();
        for (var invalid : new Fact[] {fact.toBuilder().setResourceId(UUID.randomUUID().toString()).build(),
                fact.toBuilder().setAction("unstructured").build(), fact.toBuilder().setEnvironment("QA").build(),
                fact.toBuilder().setEventId(UUID.randomUUID().toString()).build()}) {
            when(reader.read(any())).thenReturn(invalid);
            var reply = controller.event(account, id.toString(), request);
            assertThat(reply.getStatusCode().value()).isEqualTo(404);
            assertThat(reply.getBody()).isNull();
        }
    }

    @Test void expiredGrantsAreNeverForwarded() {
        var expired = new Permission(id, allowed.kind(), allowed.resource(), Instant.EPOCH, AuditTarget.LOCAL);
        when(grants.lookup(account, id)).thenReturn(Optional.of(expired));
        assertThat(controller.event(account, id.toString(), request).getStatusCode().value()).isEqualTo(404);
        verifyNoInteractions(reader);
    }

    @Test void remoteDenialsLookLikeMissingFactsAndTimeoutsAreUnavailable() {
        grant();
        when(reader.read(any())).thenThrow(Status.PERMISSION_DENIED.asRuntimeException())
                .thenThrow(Status.NOT_FOUND.asRuntimeException()).thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException());
        for (int expected : new int[] {404, 404, 503}) {
            var reply = controller.event(account, id.toString(), request);
            assertThat(reply.getStatusCode().value()).isEqualTo(expected);
            assertThat(reply.getBody()).isNull();
        }
    }
}
