package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.geography.v1.AddManualRequest;
import ec.uio.contracts.geography.v1.Coordinates;
import ec.uio.contracts.geography.v1.DiscoverRequest;
import ec.uio.contracts.geography.v1.GeographyGrpc.GeographyBlockingStub;
import ec.uio.contracts.geography.v1.GeographyRepresentation;
import ec.uio.contracts.geography.v1.GeographyResourceRequest;
import ec.uio.contracts.geography.v1.ReviewRequest;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import io.grpc.StatusRuntimeException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/studies/{studyId}/geography")
@ConditionalOnProperty(name = "uio.geography.enabled", havingValue = "true")
class GeographyController {
    private static final String KEY = "Idempotency-Key";

    private final GeographyBlockingStub geography;

    GeographyController(GeographyBlockingStub geography) {
        this.geography = geography;
    }

    @GetMapping("/establishments")
    ResponseEntity<?> establishments(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId) {
        return representation(client().listEstablishments(access(actor, studyId).build()), 200);
    }

    @GetMapping("/scope")
    ResponseEntity<?> scope(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId) {
        var result = client().getScope(access(actor, studyId).build());
        var revision = result.getRevision();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                "studyId", result.getStudyId(), "state", result.getState(), "synthetic", result.getSynthetic(),
                "coverage", result.getCoverage(), "activityCode", result.getActivityCode(), "maxRadiusM", result.getMaxRadiusM(),
                "center", Map.of("latitude", result.getCenterLatitude(), "longitude", result.getCenterLongitude()),
                "revision", Map.of("studyVersion", revision.getStudyVersion(), "controlEpoch", revision.getControlEpoch(),
                        "scopeReference", revision.getScopeReference(), "scopeVersion", revision.getScopeVersion())));
    }

    @PostMapping("/discoveries")
    ResponseEntity<?> discover(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
            @RequestHeader(KEY) String key, @RequestHeader HttpHeaders headers, @RequestBody JsonNode body) {
        fields(body, Set.of("center", "radiusM", "activityCode"));
        var request = DiscoverRequest.newBuilder().setAccess(write(actor, studyId, headers))
                .setIdempotencyKey(key).setCenter(coordinates(body.path("center"))).setRadiusM(integer(body, "radiusM"))
                .setActivityCode(text(body, "activityCode", 64)).build();
        return representation(client().discover(request), 201);
    }

    @GetMapping("/discoveries/{id}")
    ResponseEntity<?> discovery(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId, @PathVariable UUID id) {
        return representation(client().getDiscovery(resource(actor, studyId, id)), 200);
    }

    @GetMapping("/establishments/{id}")
    ResponseEntity<?> establishment(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId, @PathVariable UUID id) {
        return representation(client().getEstablishment(resource(actor, studyId, id)), 200);
    }

    @PostMapping("/establishments")
    ResponseEntity<?> manual(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
            @RequestHeader(KEY) String key, @RequestHeader HttpHeaders headers, @RequestBody JsonNode body) {
        fields(body, Set.of("name", "activityCode", "position", "sourceReference"));
        var request = AddManualRequest.newBuilder().setAccess(write(actor, studyId, headers)).setIdempotencyKey(key)
                .setName(text(body, "name", 200)).setActivityCode(text(body, "activityCode", 64))
                .setSourceReference(text(body, "sourceReference", 500));
        if (body.hasNonNull("position")) request.setPosition(coordinates(body.path("position")));
        return representation(client().addManual(request.build()), 201);
    }

    @PostMapping("/establishments/{id}/reviews")
    ResponseEntity<?> review(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId, @PathVariable UUID id,
            @RequestHeader(KEY) String key, @RequestHeader HttpHeaders headers, @RequestBody JsonNode body) {
        fields(body, Set.of("expectedVersion", "decision", "reason", "correctedName", "correctedPosition"));
        var request = ReviewRequest.newBuilder().setAccess(write(actor, studyId, headers)).setIdempotencyKey(key)
                .setEstablishmentId(id.toString()).setExpectedVersion(number(body, "expectedVersion"))
                .setDecision(text(body, "decision", 32)).setReason(text(body, "reason", 500));
        if (body.has("correctedName")) request.setCorrectedName(text(body, "correctedName", 200));
        if (body.has("correctedPosition")) request.setCorrectedPosition(coordinates(body.path("correctedPosition")));
        return representation(client().review(request.build()), 200);
    }

    private GeographyBlockingStub client() { return geography.withDeadlineAfter(12, TimeUnit.SECONDS); }

    private static GeographyResourceRequest resource(Account actor, UUID studyId, UUID id) {
        return GeographyResourceRequest.newBuilder().setAccess(access(actor, studyId)).setResourceId(id.toString()).build();
    }

    private static StudyAccess.Builder access(Account actor, UUID studyId) {
        return StudyAccess.newBuilder().setStudyId(studyId.toString()).setActor(Actor.newBuilder()
                .setAccountId(actor.id().toString()).setIssuer(actor.identity().issuer()).setSubject(actor.identity().subject().toString())
                .setActive(actor.active()).setVerified(actor.emailVerified()).addAllRoles(actor.roles().stream().map(Enum::name).toList())
                .setCorrelationId(UUID.randomUUID().toString()));
    }

    private static StudyAccess write(Account actor, UUID study, HttpHeaders headers) {
        var reference = header(headers, "X-Study-Scope");
        if (reference.isBlank() || reference.length() > 200) throw invalid();
        try {
            var revision = StudyRevision.newBuilder().setStudyVersion(Long.parseLong(header(headers, "X-Study-Version")))
                    .setControlEpoch(Long.parseLong(header(headers, "X-Study-Control-Epoch"))).setScopeReference(reference)
                    .setScopeVersion(Integer.parseInt(header(headers, "X-Study-Scope-Version")));
            if (revision.getStudyVersion() < 1 || revision.getControlEpoch() < 1 || revision.getScopeVersion() < 1) {
                throw invalid();
            }
            return access(actor, study).setExpected(revision).build();
        } catch (NumberFormatException error) {
            throw invalid();
        }
    }

    private static String header(HttpHeaders headers, String name) {
        var values = headers.get(name);
        if (values == null || values.size() != 1) throw invalid();
        return values.getFirst();
    }

    private static Coordinates coordinates(JsonNode body) {
        fields(body, Set.of("latitude", "longitude"));
        if (!body.path("latitude").isNumber() || !body.path("longitude").isNumber()) throw invalid();
        return Coordinates.newBuilder().setLatitude(body.path("latitude").doubleValue())
                .setLongitude(body.path("longitude").doubleValue()).build();
    }

    private static void fields(JsonNode body, Set<String> allowed) {
        if (!body.isObject() || !allowed.containsAll(body.propertyNames())) throw invalid();
    }

    private static int integer(JsonNode body, String field) {
        long value = number(body, field);
        if (value > Integer.MAX_VALUE) throw invalid();
        return (int) value;
    }

    private static long number(JsonNode body, String field) {
        var value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) throw invalid();
        return value.longValue();
    }

    private static String text(JsonNode body, String field, int limit) {
        var value = body.path(field);
        if (!value.isString() || value.stringValue().isBlank() || value.stringValue().length() > limit) throw invalid();
        return value.stringValue();
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_REQUEST"); }

    private static ResponseEntity<?> representation(GeographyRepresentation result, int success) {
        return ResponseEntity.status(result.getReplayed() ? 200 : success).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Replayed", Boolean.toString(result.getReplayed()))
                .body(result.getJson());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalidRequest() { return error(400, "INVALID_REQUEST"); }

    @ExceptionHandler(StatusRuntimeException.class)
    ResponseEntity<?> grpcError(StatusRuntimeException failure) {
        return switch (failure.getStatus().getCode()) {
            case INVALID_ARGUMENT -> error(400, safeCode(failure, "INVALID_REQUEST"));
            case PERMISSION_DENIED -> error(403, "STUDY_OWNER_REQUIRED");
            case NOT_FOUND -> error(404, "PRIVATE_RESOURCE_NOT_FOUND");
            case ALREADY_EXISTS, FAILED_PRECONDITION -> error(409, safeCode(failure, "CONFLICT"));
            case RESOURCE_EXHAUSTED -> error(429, "GEOGRAPHIC_QUERY_LIMIT");
            case DEADLINE_EXCEEDED -> error(504, "GEOGRAPHY_TIMEOUT");
            case UNAVAILABLE -> error(503, safeCode(failure, "GEOGRAPHY_UNAVAILABLE"));
            default -> error(502, "GEOGRAPHY_FAILURE");
        };
    }

    private static String safeCode(StatusRuntimeException error, String fallback) {
        String value = error.getStatus().getDescription();
        return value != null && value.matches("[A-Z_]{1,64}") ? value : fallback;
    }

    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
    }
}
