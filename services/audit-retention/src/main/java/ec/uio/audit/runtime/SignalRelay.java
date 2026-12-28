package ec.uio.audit.runtime;

import ec.uio.audit.domain.Environment;
import ec.uio.audit.domain.OperationalSignal;
import java.time.Clock;

/** Emit one minimal MQTT relay instruction after verifying both local streams. */
public final class SignalRelay {
    private SignalRelay() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException();
        if (QaSettings.enabled(System.getenv())) throw new IllegalArgumentException("Local relay only");
        AuditServer.stores(false);
        var signal = new OperationalSignal(Environment.LOCAL, OperationalSignal.Status.HEALTHY,
                Clock.systemUTC(), 60);
        var payload = signal.payload();
        System.out.println("{\"topic\":\"" + signal.topic() + "\",\"qos\":" + signal.qos()
                + ",\"retained\":" + signal.retained() + ",\"remainingSeconds\":" + signal.remainingSeconds()
                + ",\"payload\":{\"eventId\":\"" + payload.eventId() + "\",\"status\":\"" + payload.status()
                + "\",\"occurredAt\":\"" + payload.occurredAt() + "\"}}");
    }
}
