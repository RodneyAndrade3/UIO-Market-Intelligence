package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.StudyAccess;
import io.grpc.StatusRuntimeException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;

abstract class StudyQueryController {
    static StudyAccess access(Account actor, UUID studyId) {
        return StudyAccess.newBuilder().setStudyId(studyId.toString()).setActor(Actor.newBuilder()
                .setAccountId(actor.id().toString()).setIssuer(actor.identity().issuer()).setSubject(actor.identity().subject().toString())
                .setActive(actor.active()).setVerified(actor.emailVerified()).addAllRoles(actor.roles().stream().map(Enum::name).toList())
                .setCorrelationId(UUID.randomUUID().toString())).build();
    }

    static ResponseEntity<String> json(String document) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(document);
    }

    @ExceptionHandler(StatusRuntimeException.class)
    ResponseEntity<?> grpcError(StatusRuntimeException failure) {
        return switch (failure.getStatus().getCode()) {
            case INVALID_ARGUMENT -> error(400, "INVALID_REQUEST");
            case PERMISSION_DENIED -> error(403, "STUDY_OWNER_REQUIRED");
            case NOT_FOUND -> error(404, "PRIVATE_RESOURCE_NOT_FOUND");
            case FAILED_PRECONDITION, ALREADY_EXISTS -> error(409, "CONFLICT");
            case RESOURCE_EXHAUSTED -> error(429, "QUERY_LIMIT");
            case DEADLINE_EXCEEDED -> error(504, "QUERY_TIMEOUT");
            case UNAVAILABLE -> error(503, "QUERY_UNAVAILABLE");
            default -> error(502, "QUERY_FAILURE");
        };
    }

    private static ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
    }
}
