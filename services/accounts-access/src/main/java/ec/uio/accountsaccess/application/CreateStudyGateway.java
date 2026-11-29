package ec.uio.accountsaccess.application;

import ec.uio.accountsaccess.domain.Account;

public interface CreateStudyGateway {
    record Input(String businessIdea, String objective, String geographicReference,
                 int geographicVersion, String proposedAudience) {}
    record Study(String id, String ownerAccountId, String state, String businessIdea, String objective,
                 String geographicReference, int geographicVersion, String coverage, String geographicStatus,
                 boolean synthetic, String proposedAudience, String audienceStatus, String createdAt) {}
    record Result(Study study, boolean replayed) {}
    Result create(Account actor, String key, Input input, String correlationId);
}
