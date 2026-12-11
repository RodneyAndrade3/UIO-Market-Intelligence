package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.application.NotificationResult;
import ec.uio.accountsaccess.application.NotificationResultGateway;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** HMAC authenticates this route independently of end-user bearer authentication. */
@RestController
public class NotificationCallbackController {
    private final JdbcTemplate jdbc;
    private final NotificationResultGateway gateway;
    private final String secret;
    private final String environment;
    private final JsonMapper json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    public NotificationCallbackController(JdbcTemplate jdbc, NotificationResultGateway gateway,
            @Value("${UIO_NOTIFICATION_CALLBACK_SECRET:}") String secret,
            @Value("${UIO_ENVIRONMENT:local}") String environment) {
        this.jdbc = jdbc; this.gateway = gateway; this.secret = secret; this.environment = environment;
    }
    @PostMapping(value = "/api/v1/notification-outcomes", consumes = "application/json")
    public ResponseEntity<Map<String, Object>> receive(@RequestBody byte[] body,
            @RequestHeader(value = "X-UIO-Timestamp", defaultValue = "") String timestamp,
            @RequestHeader(value = "X-UIO-Nonce", defaultValue = "") String nonce,
            @RequestHeader(value = "X-UIO-Signature", defaultValue = "") String signature) {
        if (secret.length() < 32) return response(503, "CALLBACK_DISABLED");
        NotificationResult result;
        try {
            if (body.length > 8192 || !timestamp.matches("[0-9]{10}")
                    || !signature.matches("[a-f0-9]{64}") || !UUID.fromString(nonce).toString().equals(nonce)) {
                return response(401, "INVALID_CALLBACK");
            }
            Instant issued = Instant.ofEpochSecond(Long.parseLong(timestamp));
            if (issued.isBefore(Instant.now().minusSeconds(300)) || issued.isAfter(Instant.now().plusSeconds(30))) {
                return response(401, "EXPIRED_CALLBACK");
            }
            if (!MessageDigest.isEqual(sign(secret, environment, timestamp, nonce, body), HexFormat.of().parseHex(signature))) {
                return response(401, "INVALID_CALLBACK");
            }
            result = json.readValue(body, NotificationResult.class);
            result.validate(environment);
        } catch (RuntimeException error) {
            return response(400, "INVALID_OUTCOME");
        }
        // Autocommit before forwarding. A lost response is retried with a NEW signed nonce and the SAME outcome.
        int inserted = jdbc.update("""
                INSERT INTO accounts.notification_callback_nonce(environment, nonce) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                """, environment, UUID.fromString(nonce));
        if (inserted == 0) return response(409, "CALLBACK_REPLAY");
        try {
            return ResponseEntity.ok(Map.of("accepted", true, "replayed", gateway.record(result)));
        } catch (StatusRuntimeException error) {
            return response(error.getStatus().getCode() == Status.Code.FAILED_PRECONDITION ? 409 : 503, "OUTCOME_NOT_ACCEPTED");
        }
    }
    public static byte[] sign(String secret, String environment, String timestamp, String nonce, byte[] body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(("v1\nPOST\n/api/v1/notification-outcomes\n" + environment + "\n" + timestamp + "\n" + nonce + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException("HMAC unavailable", error);
        }
    }
    private static ResponseEntity<Map<String, Object>> response(int status, String code) {
        return ResponseEntity.status(status).body(Map.of("code", code));
    }
}
