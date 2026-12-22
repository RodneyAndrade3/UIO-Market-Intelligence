package ec.uio.studies.application;

import ec.uio.studies.domain.DraftStudy;
import ec.uio.studies.domain.StudyCommand;
import java.io.Serial;

public interface StudyStore {
    java.util.List<DraftStudy> list(java.util.UUID owner, int offset);
    record Result(DraftStudy study, boolean replayed) {}
    Result create(StudyCommand command, ScopeCatalog.Scope scope);
    final class IdempotencyConflict extends RuntimeException {
        @Serial private static final long serialVersionUID = 1L;
    }
}
