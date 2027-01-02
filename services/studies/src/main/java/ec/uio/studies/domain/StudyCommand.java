package ec.uio.studies.domain;

import java.util.UUID;

public record StudyCommand(UUID owner, String key, String businessIdea, String objective,
                           String geographicReference, int geographicVersion, String proposedAudience,
                           UUID correlationId, StudyLocation location) {
    public StudyCommand(UUID owner, String key, String idea, String objective, String reference, int version,
                        String audience, UUID correlationId) {
        this(owner, key, idea, objective, reference, version, audience, correlationId, null);
    }

    public StudyCommand {
        if (owner == null || correlationId == null) throw new IllegalArgumentException("INVALID_ACTOR");
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) throw new IllegalArgumentException("INVALID_IDEMPOTENCY_KEY");
        businessIdea = text(businessIdea, 500, "INVALID_BUSINESS_IDEA");
        objective = text(objective, 2000, "INVALID_OBJECTIVE");
        geographicReference = text(geographicReference, 200, "INCOMPLETE_GEOGRAPHIC_REFERENCE");
        if (geographicVersion < 1) throw new IllegalArgumentException("INCOMPLETE_GEOGRAPHIC_REFERENCE");
        if (proposedAudience == null) proposedAudience = "";
        if (proposedAudience.length() > 1000) throw new IllegalArgumentException("INVALID_PROPOSED_AUDIENCE");
    }
    private static String text(String value, int max, String code) {
        if (value == null || value.isBlank() || value.length() > max) throw new IllegalArgumentException(code);
        return value;
    }
}
