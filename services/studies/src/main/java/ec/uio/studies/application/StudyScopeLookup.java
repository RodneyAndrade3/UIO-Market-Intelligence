package ec.uio.studies.application;

import java.util.Optional;
import java.util.UUID;

public interface StudyScopeLookup {
    record StudyScope(UUID studyId, UUID ownerId, String state, long version, long epoch,
                      String reference, int scopeVersion, boolean synthetic) {}

    Optional<StudyScope> find(UUID studyId, UUID ownerId);
}
