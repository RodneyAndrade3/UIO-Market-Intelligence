package ec.uio.studies.application;

import ec.uio.studies.domain.StudyLocation;
import java.util.Optional;
import java.util.UUID;

public interface StudyScopeLookup {
    record StudyScope(UUID studyId, UUID ownerId, String state, long version, long epoch,
                      String reference, int scopeVersion, boolean synthetic, StudyLocation location) {}

    Optional<StudyScope> find(UUID studyId, UUID ownerId);
}
