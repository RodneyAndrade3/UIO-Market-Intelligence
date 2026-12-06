package ec.uio.evidence.application;

import ec.uio.evidence.domain.Records.Fence;
import java.util.Set;
import java.util.UUID;

@FunctionalInterface
public interface StudyAuthorization {
    record Actor(UUID accountId, String issuer, UUID subject, Set<String> roles, String correlationId) { }

    record Access(Actor actor, UUID studyId, Fence expected) { }

    record Authorized(UUID studyId, UUID owner, Fence revision, String activityCode, StudyArea area) { }

    record StudyArea(double latitude, double longitude, int radiusMeters) {
        public StudyArea {
            if (!Double.isFinite(latitude) || Math.abs(latitude) > 90
                    || !Double.isFinite(longitude) || Math.abs(longitude) > 180 || radiusMeters <= 0) {
                throw new IllegalArgumentException("Invalid study area");
            }
        }
    }

    enum Operation { READ, WRITE }

    Authorized resolve(Access access, Operation operation);
}
