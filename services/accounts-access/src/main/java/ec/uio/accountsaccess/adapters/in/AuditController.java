package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.adapters.out.AuditGrants;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.audit.v1.AuditRetentionGrpc.AuditRetentionBlockingStub;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import io.grpc.StatusRuntimeException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "uio.audit.enabled", havingValue = "true")
@RequestMapping("/api/v1/audit")
final class AuditController {
    private static final Set<String> ACTIONS = Set.of("CREATE", "READ", "UPDATE", "EXPORT", "RESTRICT",
            "SUPPRESS", "RESTORE", "PROVIDER_CALL", "MODEL_CALL");
    private static final Set<String> RESULTS = Set.of("SUCCESS", "DENIED", "FAILED");
    private final AuditGrants grants;
    private final AuditRetentionBlockingStub reader;

    AuditController(AuditGrants grants, AuditRetentionBlockingStub reader) {
        this.grants = grants;
        this.reader = reader;
    }

    @GetMapping("/access")
    ResponseEntity<?> available(@AuthenticationPrincipal Account account, HttpServletRequest request) {
        if (request.getQueryString() != null || grants.lookup(account, null).isEmpty()) return empty(404);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("available", true));
    }

    @GetMapping("/events/{eventId}")
    ResponseEntity<?> event(@AuthenticationPrincipal Account account, @PathVariable String eventId,
                            HttpServletRequest request) {
        if (request.getQueryString() != null || !canonical(eventId)) return empty(404);
        UUID id = UUID.fromString(eventId);
        var permission = grants.lookup(account, id).orElse(null);
        Instant now = Instant.now();
        if (permission == null || !now.isBefore(permission.until())) return empty(404);
        Instant expires = now.plusSeconds(30).isBefore(permission.until()) ? now.plusSeconds(30) : permission.until();
        var grant = Grant.newBuilder().setEventId(eventId).setReaderId(account.id().toString())
                .setResourceKind(permission.kind()).setResourceId(permission.resource().toString())
                .setEnvironment(permission.target().name()).setActive(account.active()).setVerified(account.emailVerified())
                .setAuditRead(true).setValidFrom(now.toString()).setValidUntil(expires.toString()).build();
        Fact fact;
        try {
            fact = reader.withDeadlineAfter(3, TimeUnit.SECONDS).read(grant);
        } catch (StatusRuntimeException failure) {
            return switch (failure.getStatus().getCode()) {
                case NOT_FOUND, PERMISSION_DENIED, INVALID_ARGUMENT -> empty(404);
                default -> empty(503);
            };
        }
        // Recheck the exact permission after the remote call. Never return raw transport data.
        if (!matches(fact, grant) || grants.lookup(account, id).filter(permission::equals).isEmpty()
                || !Instant.now().isBefore(expires)) return empty(404);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                "eventId", eventId, "actorId", fact.getActorId(), "action", fact.getAction(),
                "resourceKind", permission.kind(), "resourceId", permission.resource(),
                "environment", permission.target().name(), "result", fact.getResult(), "occurredAt", fact.getOccurredAt(),
                "correlationId", fact.getCorrelationId()));
    }

    private static boolean matches(Fact fact, Grant grant) {
        try {
            return fact.getEventId().equals(grant.getEventId()) && fact.getEnvironment().equals(grant.getEnvironment())
                    && fact.getResourceId().equals(grant.getResourceId())
                    && fact.getResourceKind().equals(grant.getResourceKind())
                    && canonical(fact.getActorId()) && canonical(fact.getCorrelationId())
                    && ACTIONS.contains(fact.getAction()) && RESULTS.contains(fact.getResult())
                    && Instant.parse(fact.getOccurredAt()).toString().equals(fact.getOccurredAt());
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    private static boolean canonical(String value) {
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> unavailable() { return empty(503); }

    private static ResponseEntity<Void> empty(int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
