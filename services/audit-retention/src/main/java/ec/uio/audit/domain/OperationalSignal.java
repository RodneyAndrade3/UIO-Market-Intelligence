package ec.uio.audit.domain;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Local MQTT 5 publication intent. Retries reuse the event and consume its original lifetime. */
public final class OperationalSignal {
    public enum Status { HEALTHY, DEGRADED, RESTORE_BLOCKED }
    public record Payload(UUID eventId, Status status, Instant occurredAt) {}

    private final Environment environment;
    private final Payload payload;
    private final Clock clock;
    private final Instant expiresAt;

    public OperationalSignal(Environment environment, Status status, Clock clock, int lifetimeSeconds) {
        if (lifetimeSeconds < 1 || lifetimeSeconds > 300) throw new IllegalArgumentException("Invalid TTL");
        this.environment = Objects.requireNonNull(environment);
        this.clock = Objects.requireNonNull(clock);
        payload = new Payload(UUID.randomUUID(), Objects.requireNonNull(status), clock.instant());
        expiresAt = payload.occurredAt().plusSeconds(lifetimeSeconds);
    }

    public String topic() {
        return "uio/" + environment.name().toLowerCase(Locale.ROOT) + "/ms-10/operational/v1";
    }

    public int qos() { return 1; }
    public boolean retained() { return false; }
    public Payload payload() { return payload; }

    public long remainingSeconds() {
        Instant now = clock.instant();
        long seconds = Duration.between(now, expiresAt).toSeconds();
        if (now.isBefore(payload.occurredAt()) || seconds <= 0) {
            throw new IllegalStateException("Signal outside publication window");
        }
        return seconds;
    }
}
