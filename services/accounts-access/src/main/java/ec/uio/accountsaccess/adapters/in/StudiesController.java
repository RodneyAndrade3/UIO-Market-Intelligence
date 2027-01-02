package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.application.ListStudiesGateway;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import ec.uio.accountsaccess.domain.Account;
import io.grpc.StatusRuntimeException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
public class StudiesController {
    private final CreateStudyGateway gateway;
    private final ListStudiesGateway listing;
    public StudiesController(CreateStudyGateway gateway, ListStudiesGateway listing) {
        this.gateway = gateway;
        this.listing = listing;
    }

    @GetMapping("/api/v1/studies")
    public ResponseEntity<?> list(@AuthenticationPrincipal Account account,
                                  @RequestParam(defaultValue = "0") int offset) {
        if (!account.canSignIn() || !account.roles().contains(Account.Role.STUDY_OWNER)) return error(403, "STUDY_OWNER_REQUIRED");
        if (offset < 0) return error(400, "INVALID_OFFSET");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(listing.list(account, offset));
    }

    @PostMapping("/api/v1/studies")
    public ResponseEntity<?> create(@AuthenticationPrincipal Account account,
                                    @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                    @RequestBody JsonNode body) {
        if (!account.canSignIn() || !account.roles().contains(Account.Role.STUDY_OWNER)) return error(403, "STUDY_OWNER_REQUIRED");
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) return error(400, "INVALID_IDEMPOTENCY_KEY");
        var allowed = java.util.Set.of("businessIdea", "objective", "geographicReference", "geographicVersion",
                "proposedAudience", "location");
        if (!body.isObject() || !allowed.containsAll(body.propertyNames())) return error(400, "INVALID_REQUEST_FIELDS");
        if (!text(body, "businessIdea", 500, true) || !text(body, "objective", 2000, true)
                || !text(body, "geographicReference", 200, true) || !text(body, "proposedAudience", 1000, false)
                || !body.path("geographicVersion").isIntegralNumber() || !body.path("geographicVersion").canConvertToInt()
                || body.path("geographicVersion").asInt() < 1) return error(400, "INVALID_STUDY_INPUT");
        CreateStudyGateway.Location location = null;
        if (body.has("location")) {
            var point = body.path("location");
            var radius = point.path("radiusM");
            if (!point.isObject() || point.size() != 3
                    || !point.path("latitude").isNumber() || !point.path("longitude").isNumber()
                    || !radius.isIntegralNumber() || !radius.canConvertToInt()) return error(400, "INVALID_STUDY_LOCATION");
            location = new CreateStudyGateway.Location(point.path("latitude").asDouble(),
                    point.path("longitude").asDouble(), radius.asInt());
        }
        String correlation = UUID.randomUUID().toString();
        var result = gateway.create(account, key, new CreateStudyGateway.Input(body.path("businessIdea").stringValue(),
                body.path("objective").stringValue(), body.path("geographicReference").stringValue(),
                body.path("geographicVersion").asInt(), body.has("proposedAudience") ? body.path("proposedAudience").stringValue() : "",
                location), correlation);
        return ResponseEntity.status(result.replayed() ? 200 : 201).cacheControl(CacheControl.noStore())
                .header("Idempotency-Replayed", Boolean.toString(result.replayed())).header("X-Correlation-Id", correlation)
                .body(result.study());
    }
    private static boolean text(JsonNode body, String field, int max, boolean required) {
        var value = body.path(field);
        return (!required && value.isMissingNode()) || (value.isString() && value.stringValue().length() <= max
                && (!required || !value.stringValue().isBlank()));
    }
    @ExceptionHandler(StatusRuntimeException.class)
    ResponseEntity<?> grpcError(StatusRuntimeException error) {
        return switch (error.getStatus().getCode()) {
            case INVALID_ARGUMENT -> error(400, safeCode(error.getStatus().getDescription()));
            case ALREADY_EXISTS -> error(409, "IDEMPOTENCY_CONFLICT");
            case PERMISSION_DENIED -> error(403, "STUDY_OWNER_REQUIRED");
            case DEADLINE_EXCEEDED -> error(504, "STUDIES_TIMEOUT");
            case UNAVAILABLE -> error(503, "STUDIES_UNAVAILABLE");
            default -> error(502, "STUDIES_FAILURE");
        };
    }
    private static String safeCode(String value) { return value != null && value.matches("[A-Z_]{1,64}") ? value : "INVALID_REQUEST"; }
    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
    }
}
