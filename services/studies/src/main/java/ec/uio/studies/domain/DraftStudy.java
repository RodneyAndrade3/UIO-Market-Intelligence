package ec.uio.studies.domain;

import java.time.Instant;
import java.util.UUID;

public record DraftStudy(UUID id, UUID ownerAccountId, String state, String businessIdea,
                         String objective, String geographicReference, int geographicVersion,
                         String coverage, String geographicStatus, boolean synthetic,
                         String proposedAudience, String audienceStatus, Instant createdAt) {}
