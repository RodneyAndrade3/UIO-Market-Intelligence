package ec.uio.studies;

import ec.uio.studies.adapters.out.MessagingSettings;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;
import java.util.Map;

final class DeliveryTestConnections {
    private DeliveryTestConnections() { }
    static MessagingSettings settings() {
        return MessagingSettings.from(environment());
    }
    static StandardEnvironment environment() {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("delivery-test", Map.of(
                "uio.environment", "test", "uio.delivery.enabled", "true",
                "uio.delivery.kafka-bootstrap", required("DELIVERY_KAFKA"),
                "uio.delivery.rabbit-host", "localhost", "uio.delivery.rabbit-port", required("DELIVERY_RABBIT_PORT"),
                "uio.delivery.rabbit-user", required("DELIVERY_RABBIT_USER"),
                "uio.delivery.rabbit-password", required("DELIVERY_RABBIT_PASSWORD"), "uio.delivery.rabbit-vhost", "uio-test")));
        return env;
    }
    private static String required(String name) { return java.util.Objects.requireNonNull(System.getenv(name), name); }
}
