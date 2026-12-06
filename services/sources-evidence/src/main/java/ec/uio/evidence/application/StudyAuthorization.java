package ec.uio.evidence.application;

import ec.uio.evidence.domain.Records.Fence;
import java.util.Set;
import java.util.UUID;

@FunctionalInterface
public interface StudyAuthorization {
    record Actor(UUID accountId, String issuer, UUID subject, Set<String> roles, String correlationId) { }

    record Access(Actor actor, UUID studyId, Fence expected) { }

    record Authorized(UUID studyId, UUID owner, Fence revision, String activityCode) { }

    enum Operation { READ, WRITE }

    Authorized resolve(Access access, Operation operation);
}
