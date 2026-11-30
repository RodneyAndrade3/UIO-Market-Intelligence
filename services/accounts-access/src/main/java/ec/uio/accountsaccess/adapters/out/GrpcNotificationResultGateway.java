package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.NotificationResult;
import ec.uio.accountsaccess.application.NotificationResultGateway;
import ec.uio.contracts.studies.v1.NotificationOutcome;
import ec.uio.contracts.studies.v1.StudiesGrpc;
import io.grpc.ManagedChannel;
import java.util.concurrent.TimeUnit;

public final class GrpcNotificationResultGateway implements NotificationResultGateway {
    private final ManagedChannel channel;
    public GrpcNotificationResultGateway(ManagedChannel channel) { this.channel = channel; }
    @Override public boolean record(NotificationResult result) {
        return StudiesGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                .recordNotificationOutcome(NotificationOutcome.newBuilder().setSchemaVersion(result.schemaVersion())
                        .setEnvironment(result.environment()).setCommandId(result.commandId()).setEventId(result.eventId())
                        .setCorrelationId(result.correlationId()).setExecutionId(result.executionId())
                        .setNotificationId(result.notificationId()).setStatus(result.status()).setCompletedAt(result.completedAt()).build())
                .getReplayed();
    }
}
