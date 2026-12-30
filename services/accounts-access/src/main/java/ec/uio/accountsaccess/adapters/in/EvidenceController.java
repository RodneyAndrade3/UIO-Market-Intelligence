package ec.uio.accountsaccess.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.evidence.v1.Action;
import ec.uio.contracts.evidence.v1.EvidenceRequest;
import ec.uio.contracts.evidence.v1.EvidenceStudyRevision;
import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc;
import ec.uio.contracts.studies.v1.Actor;
import io.grpc.StatusRuntimeException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty("uio.evidence.host")
@RequestMapping("/api/v1/studies/{studyId}/evidence")
public final class EvidenceController {
    private final SourcesEvidenceGrpc.SourcesEvidenceBlockingStub evidence;

    public EvidenceController(SourcesEvidenceGrpc.SourcesEvidenceBlockingStub evidence) {
        this.evidence = evidence;
    }

    @PutMapping(path = "/sources/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> source(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                             @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.REGISTER_SOURCE, request);
    }

    @PutMapping(path = "/sources/{id}/rights", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> rights(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                             @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.CHANGE_RIGHTS, request);
    }

    @PutMapping(path = "/items/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> manual(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                              @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.ENTER, request);
    }

    @GetMapping("/items")
    ResponseEntity<?> items(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                            HttpServletRequest request) {
        return call(envelope(actor, studyId, studyId, Action.LIST_ITEMS, request));
    }

    @GetMapping("/items/{id}")
    ResponseEntity<?> item(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                           @PathVariable UUID id, HttpServletRequest request) {
        return call(envelope(actor, studyId, id, Action.READ, request));
    }

    @PostMapping(path = "/items/{id}/review", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> review(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                              @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.REVIEW, request);
    }

    @PutMapping(path = "/imports/{id}", consumes = "text/csv")
    ResponseEntity<?> prepare(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                               @PathVariable UUID id, @RequestParam UUID sourceId, @RequestParam String type,
                               HttpServletRequest request) throws IOException {
        byte[] csv = request.getInputStream().readNBytes(5_000_001);
        if (csv.length > 5_000_000) {
            return error(413, "TOO_LARGE");
        }
        return call(envelope(actor, studyId, id, Action.PREPARE_IMPORT, request).setCsv(ByteString.copyFrom(csv))
                .setSourceId(sourceId.toString()).setEvidenceType(type));
    }

    @GetMapping("/imports/{id}")
    ResponseEntity<?> readImport(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                 @PathVariable UUID id, HttpServletRequest request) {
        return call(envelope(actor, studyId, id, Action.READ_IMPORT, request));
    }

    @PostMapping(path = "/imports/{id}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> confirm(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                              @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.CONFIRM_IMPORT, request);
    }

    @PutMapping(path = "/publications/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> queue(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                            @PathVariable UUID id, HttpServletRequest request) throws IOException {
        return json(actor, studyId, id, Action.QUEUE_PUBLICATION, request);
    }

    @GetMapping("/publications/{id}")
    ResponseEntity<?> publication(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  @PathVariable UUID id, HttpServletRequest request) {
        return call(envelope(actor, studyId, id, Action.READ_PUBLICATION, request));
    }

    @PostMapping("/publications/{id}/dispatch")
    ResponseEntity<?> dispatch(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                               @PathVariable UUID id, HttpServletRequest request) {
        return call(envelope(actor, studyId, id, Action.RETRY_PUBLICATION, request));
    }

    private ResponseEntity<?> json(Account actor, UUID study, UUID id, Action action, HttpServletRequest request)
            throws IOException {
        byte[] body = request.getInputStream().readNBytes(32 * 1024 + 1);
        if (body.length > 32 * 1024) {
            return error(413, "TOO_LARGE");
        }
        return call(envelope(actor, study, id, action, request).setJsonBody(ByteString.copyFrom(body)));
    }

    private static EvidenceRequest.Builder envelope(Account account, UUID study, UUID id, Action action,
                                                     HttpServletRequest request) {
        var actor = Actor.newBuilder().setAccountId(account.id().toString()).setIssuer(account.identity().issuer())
                .setSubject(account.identity().subject().toString()).setActive(account.active())
                .setVerified(account.emailVerified()).addAllRoles(account.roles().stream().map(Enum::name).toList())
                .setCorrelationId(UUID.randomUUID().toString());
        var result = EvidenceRequest.newBuilder().setAction(action).setStudyId(study.toString())
                .setResourceId(id.toString()).setActor(actor);
        String version = request.getHeader("X-Study-Version");
        String epoch = request.getHeader("X-Study-Control-Epoch");
        String scope = request.getHeader("X-Study-Scope");
        String scopeVersion = request.getHeader("X-Study-Scope-Version");
        if (version != null || epoch != null || scope != null || scopeVersion != null) {
            if (version == null || epoch == null || scopeVersion == null || scope == null
                    || scope.isBlank() || scope.length() > 200) {
                throw new IllegalArgumentException("Invalid study revision");
            }
            long versionNumber = Long.parseLong(version);
            long epochNumber = Long.parseLong(epoch);
            int scopeNumber = Integer.parseInt(scopeVersion);
            if (versionNumber < 1 || epochNumber < 0 || scopeNumber < 1) {
                throw new IllegalArgumentException("Invalid study revision");
            }
            result.setExpected(EvidenceStudyRevision.newBuilder().setStudyVersion(versionNumber)
                    .setControlEpoch(epochNumber).setScopeReference(scope).setScopeVersion(scopeNumber));
        }
        return result;
    }

    private ResponseEntity<?> call(EvidenceRequest.Builder request) {
        var reply = evidence.withDeadlineAfter(8, TimeUnit.SECONDS).execute(request.build());
        return ResponseEntity.status(reply.getHttpStatus()).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(reply.getJsonBody().toByteArray());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid() {
        return error(400, "INVALID_STUDY_REVISION");
    }

    @ExceptionHandler(StatusRuntimeException.class)
    ResponseEntity<?> unavailable(StatusRuntimeException error) {
        return switch (error.getStatus().getCode()) {
            case DEADLINE_EXCEEDED -> error(504, "EVIDENCE_TIMEOUT");
            case UNAVAILABLE -> error(503, "EVIDENCE_UNAVAILABLE");
            default -> error(502, "EVIDENCE_FAILURE");
        };
    }

    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
    }
}
