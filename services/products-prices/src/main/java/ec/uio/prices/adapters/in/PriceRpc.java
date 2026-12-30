package ec.uio.prices.adapters.in;

import ec.uio.prices.application.PriceStore;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.DateTimeException;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PriceRpc {
    private static final Logger LOG = LoggerFactory.getLogger(PriceRpc.class);
    private static final Set<String> REASONS = Set.of("INVALID_PAGE", "INVALID_EVIDENCE_REVISION",
            "INCOMPATIBLE_UNIT", "INACTIVE_ESTABLISHMENT", "PRICE_LIMIT");

    private PriceRpc() { }

    static UUID id(String raw) {
        var id = UUID.fromString(raw);
        if (!id.toString().equalsIgnoreCase(raw)) throw new IllegalArgumentException("INVALID_ID");
        return id;
    }

    static <T> void reply(StreamObserver<T> observer, Supplier<T> operation) {
        try {
            observer.onNext(operation.get());
            observer.onCompleted();
        } catch (PriceStore.Conflict conflict) {
            observer.onError(Status.ALREADY_EXISTS.withDescription(conflict.getMessage()).asRuntimeException());
        } catch (IllegalArgumentException | DateTimeException invalid) {
            String reason = invalid.getMessage();
            observer.onError(Status.INVALID_ARGUMENT.withDescription(reason != null && REASONS.contains(reason)
                    ? reason : "INVALID_PRICE_FIELDS").asRuntimeException());
        } catch (StatusRuntimeException remote) {
            // Never forward transport internals or arbitrary upstream descriptions.
            var status = switch (remote.getStatus().getCode()) {
                case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT.withDescription("INVALID_STUDY_ACCESS");
                case NOT_FOUND, PERMISSION_DENIED -> Status.NOT_FOUND.withDescription("PRIVATE_RESOURCE_NOT_FOUND");
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION.withDescription("STALE_STUDY_SCOPE");
                default -> Status.UNAVAILABLE.withDescription("PRICES_UNAVAILABLE");
            };
            observer.onError(status.asRuntimeException());
        } catch (RuntimeException unexpected) {
            LOG.error("Price operation failed ({})", unexpected.getClass().getSimpleName());
            observer.onError(Status.UNAVAILABLE.withDescription("PRICES_UNAVAILABLE").asRuntimeException());
        }
    }
}
