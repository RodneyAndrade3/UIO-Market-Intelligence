package ec.uio.accountsaccess;

import ec.uio.accountsaccess.adapters.in.NotificationCallbackController;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NotificationSignatureTest {
    @Test void signatureBindsOriginalBytesRouteEnvironmentTimestampAndNonce() {
        String secret = "synthetic-test-only-secret-with-32-characters";
        byte[] original = "{\"status\":\"NOTIFIED\"}".getBytes(StandardCharsets.UTF_8);
        byte[] signature = NotificationCallbackController.sign(secret, "test", "1800000000", "nonce-a", original);
        assertThat(signature).hasSize(32);
        for (byte[] changed : new byte[][]{
            NotificationCallbackController.sign(secret, "qa", "1800000000", "nonce-a", original),
            NotificationCallbackController.sign(secret, "test", "1800000001", "nonce-a", original),
            NotificationCallbackController.sign(secret, "test", "1800000000", "nonce-b", original),
            NotificationCallbackController.sign(secret, "test", "1800000000", "nonce-a",
                    "{ \"status\":\"NOTIFIED\"}".getBytes(StandardCharsets.UTF_8))
        }) assertThat(Arrays.equals(signature, changed)).isFalse();
    }
}
