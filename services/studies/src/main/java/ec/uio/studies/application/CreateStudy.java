package ec.uio.studies.application;

import ec.uio.studies.domain.StudyCommand;

public final class CreateStudy {
    private final ScopeCatalog scopes;
    private final StudyStore store;
    public CreateStudy(ScopeCatalog scopes, StudyStore store) { this.scopes = scopes; this.store = store; }
    public StudyStore.Result create(StudyCommand command) {
        return store.create(command, scopes.resolve(command.geographicReference(), command.geographicVersion(), command.location()));
    }
}
