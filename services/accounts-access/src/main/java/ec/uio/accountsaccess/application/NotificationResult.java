package ec.uio.accountsaccess.application;

import java.time.Instant;
import java.util.UUID;

/** Versioned, minimal outcome; framework-independent application boundary. */
public record NotificationResult(int schemaVersion, String environment, String commandId, String eventId,
                                 String correlationId, String executionId, String notificationId,
                                 String status, String completedAt) {
    public void validate(String expectedEnvironment) {
        if (schemaVersion != 1 || environment == null || !environment.matches("[a-z][a-z0-9-]{0,31}")
                || !expectedEnvironment.equals(environment)
                || executionId == null || !executionId.matches("[0-9]{1,32}")
                || !("NOTIFIED".equals(status) || "FAILED".equals(status))) {
            throw new IllegalArgumentException("INVALID_OUTCOME");
        }
        for (String id : new String[]{commandId, eventId, correlationId, notificationId}) {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("INVALID_OUTCOME");
        }
        Instant.parse(completedAt);
    }
}
