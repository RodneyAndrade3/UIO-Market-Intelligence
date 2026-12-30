package ec.uio.accountsaccess.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.studies.v1.StudyRevision;
import ec.uio.contracts.surveys.v1.OwnerAction;
import ec.uio.contracts.surveys.v1.OwnerRequest;
import ec.uio.contracts.surveys.v1.PublicRequest;
import ec.uio.contracts.surveys.v1.SurveyReply;
import ec.uio.contracts.surveys.v1.SurveysGrpc.SurveysBlockingStub;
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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnProperty(name = "uio.surveys.enabled", havingValue = "true")
final class SurveyController extends StudyQueryController {
    private static final String ROOT = "/api/v1/studies/{studyId}/surveys";
    private static final int MAX_BYTES = 128 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final SurveysBlockingStub client;

    SurveyController(SurveysBlockingStub client) {
        this.client = client;
    }

    @GetMapping({ROOT, ROOT + "/{id}"})
    ResponseEntity<byte[]> read(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                @PathVariable(required = false) UUID id) {
        return owner(actor, studyId, id, id == null ? OwnerAction.LIST : OwnerAction.READ, null);
    }

    @GetMapping(ROOT + "/{id}/summary")
    ResponseEntity<byte[]> summary(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                   @PathVariable UUID id) {
        return owner(actor, studyId, id, OwnerAction.SUMMARY, null);
    }

    @PostMapping(path = {ROOT, ROOT + "/{id}/{action:edit|approve|publish|close|revoke}"},
            consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> change(@AuthenticationPrincipal Account actor, @PathVariable UUID studyId,
                                  @PathVariable(required = false) UUID id,
                                  @PathVariable(required = false) String action,
                                  HttpServletRequest request) {
        var command = action == null ? OwnerAction.CREATE : OwnerAction.valueOf(action.toUpperCase(java.util.Locale.ROOT));
        return owner(actor, studyId, id, command, request);
    }

    private ResponseEntity<byte[]> owner(Account actor, UUID studyId, UUID id, OwnerAction action,
                                         HttpServletRequest request) {
        var principal = access(actor, studyId).toBuilder();
        var command = OwnerRequest.newBuilder().setAction(action);
        if (id != null) command.setId(id.toString());
        if (request != null) {
            String reference = request.getHeader("X-Study-Scope");
            if (reference == null || reference.isBlank()) throw new IllegalArgumentException();
            principal.setExpected(StudyRevision.newBuilder()
                    .setStudyVersion(Long.parseLong(request.getHeader("X-Study-Version")))
                    .setControlEpoch(Long.parseLong(request.getHeader("X-Study-Control-Epoch")))
                    .setScopeReference(reference)
                    .setScopeVersion(Integer.parseInt(request.getHeader("X-Study-Scope-Version"))));
            command.setPayload(ByteString.copyFrom(body(request)));
        }
        var reply = client.withDeadlineAfter(5, TimeUnit.SECONDS).owner(command.setAccess(principal).build());
        return response(reply, action == OwnerAction.CREATE ? 201 : 200);
    }

    // The capability is in the POST body only. Public callers never supply a StudyAccess.
    @PostMapping(path = "/api/v1/public/surveys/{operation:form|responses}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> participate(@PathVariable String operation, HttpServletRequest request) {
        var input = JSON.readTree(body(request));
        boolean submit = "responses".equals(operation);
        if (input == null || !input.isObject() || input.size() != (submit ? 2 : 1)
                || !input.path("token").isString() || (submit && !input.path("submission").isObject())) {
            throw new IllegalArgumentException();
        }
        var call = PublicRequest.newBuilder().setSubmit(submit).setToken(input.get("token").asString());
        if (submit) call.setPayload(ByteString.copyFrom(JSON.writeValueAsBytes(input.get("submission"))));
        return response(client.withDeadlineAfter(5, TimeUnit.SECONDS).publicForm(call.build()), 200);
    }

    private static byte[] body(HttpServletRequest request) {
        try {
            var bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new TooLarge();
            if (bytes.length == 0) throw new IllegalArgumentException();
            return bytes;
        } catch (IOException error) {
            throw new IllegalArgumentException();
        }
    }

    private static ResponseEntity<byte[]> response(SurveyReply reply, int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(reply.getPayload().toByteArray());
    }

    private static final class TooLarge extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
    }

    @ExceptionHandler({IllegalArgumentException.class, JacksonException.class})
    ResponseEntity<?> invalid(RuntimeException error) {
        return ResponseEntity.status(error instanceof TooLarge ? 413 : 400)
                .cacheControl(CacheControl.noStore()).body(Map.of("code", "INVALID_REQUEST"));
    }
}
