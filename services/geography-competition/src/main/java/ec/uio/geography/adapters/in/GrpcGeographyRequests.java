package ec.uio.geography.adapters.in;

import ec.uio.contracts.geography.v1.Coordinates;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.geography.domain.Geography.Access;
import ec.uio.geography.domain.Geography.Actor;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Rejection;
import ec.uio.geography.domain.Geography.Revision;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GrpcGeographyRequests {
    private static final Logger LOG = LoggerFactory.getLogger(GrpcGeographyRequests.class);
    private GrpcGeographyRequests() {}

    static Access access(StudyAccess input) {
        var actor = input.getActor();
        var revision = input.getExpected();
        return new Access(new Actor(uuid(actor.getAccountId()), actor.getIssuer(), uuid(actor.getSubject()),
                actor.getActive(), actor.getVerified(), actor.getRolesList(), actor.getCorrelationId()),
                uuid(input.getStudyId()), input.hasExpected() ? new Revision(revision.getStudyVersion(),
                revision.getControlEpoch(), revision.getScopeReference(), revision.getScopeVersion()) : null);
    }

    static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // Use a stable error for malformed UUIDs.
        }
        throw new Rejection(Problem.INVALID, "INVALID_ID");
    }

    static Point point(Coordinates value) {
        if (!value.hasLatitude() || !value.hasLongitude()) {
            throw new Rejection(Problem.INVALID, "INVALID_WGS84_COORDINATES");
        }
        return new Point(value.getLatitude(), value.getLongitude());
    }

    static <T> void reply(StreamObserver<T> observer, Supplier<T> call) {
        try {
            observer.onNext(call.get());
            observer.onCompleted();
        } catch (Rejection error) {
            var status = switch (error.problem()) {
                case INVALID -> Status.INVALID_ARGUMENT;
                case NOT_FOUND -> Status.NOT_FOUND;
                case CONFLICT -> Status.ALREADY_EXISTS;
                case STALE -> Status.FAILED_PRECONDITION;
                case FORBIDDEN -> Status.PERMISSION_DENIED;
                case LIMIT -> Status.RESOURCE_EXHAUSTED;
                case UNAVAILABLE -> Status.UNAVAILABLE;
            };
            observer.onError(status.withDescription(error.getMessage()).asRuntimeException());
        } catch (RuntimeException error) {
            LOG.error("Geography operation failed ({})", error.getClass().getSimpleName());
            observer.onError(Status.UNAVAILABLE.withDescription("GEOGRAPHY_UNAVAILABLE").asRuntimeException());
        }
    }
}
