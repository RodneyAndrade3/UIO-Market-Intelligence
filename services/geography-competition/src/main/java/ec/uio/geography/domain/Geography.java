package ec.uio.geography.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class Geography {
    private Geography() {}

    public record Point(double latitude, double longitude) {
        public Point {
            if (!Double.isFinite(latitude) || latitude < -90 || latitude > 90
                    || !Double.isFinite(longitude) || longitude < -180 || longitude > 180) {
                throw new Rejection(Problem.INVALID, "INVALID_WGS84_COORDINATES");
            }
            if (latitude == 0) latitude = 0;
            if (longitude == 0) longitude = 0;
        }
    }

    public record Revision(long studyVersion, long controlEpoch, String scopeReference, int scopeVersion) {}
    public record Actor(UUID accountId, String issuer, UUID subject, boolean active, boolean verified,
                        List<String> roles, String correlationId) {}
    public record Access(Actor actor, UUID studyId, Revision expected) {}
    public record Scope(UUID studyId, UUID ownerId, String state, Revision revision, Point center,
                        int maxRadiusM, String activityCode, String coverage, boolean synthetic) {}
    public record Query(Point center, int radiusM, String activityCode) {}
    public enum Kind { COMPETITOR, CONTEXT }
    public enum Outcome { SUCCEEDED, EMPTY, PARTIAL, FAILED }
    public enum Decision { PENDING, ACCEPTED, CORRECTED, REJECTED }
    public enum Problem { INVALID, NOT_FOUND, CONFLICT, STALE, FORBIDDEN, LIMIT, UNAVAILABLE }

    public static final class Rejection extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Problem problem;

        public Rejection(Problem problem, String code) {
            super(code);
            this.problem = problem;
        }

        public Problem problem() { return problem; }
    }

    public record Place(String featureId, String name, String category, Point position) {}
    public record Source(String provider, String dataset, String release, String license,
                         String attribution, String coverage, boolean synthetic) {}
    public record Batch(List<Place> places, String limitation, boolean failed) {}
    public record Match(UUID establishmentId, String featureId, String name, String category, Kind kind,
                        Point position, double distanceM) {}
    public record Coverage(int inspected, int geolocated, int competitors, int context, int missingCoordinates,
                           int duplicates, int outsideRadius, int excludedActivity, int truncated,
                           int outboundRequests, int outboundRequestLimit, int candidateLimit,
                           int dailyStudyQueryLimit, int dailyOwnerQueryLimit, int categoryMappingVersion, String limitation) {}
    public record Discovery(UUID id, UUID studyId, Revision revision, Query query, Outcome outcome,
                            Source source, Instant retrievedAt, Coverage coverage, List<Match> matches) {}
    public record Establishment(UUID id, UUID studyId, long version, String name, String category, Point position,
                                String origin, String sourceReference, String attribution, Instant observedAt,
                                Decision decision, String reason, UUID reviewedBy, Instant reviewedAt) {}
    public record Review(long expectedVersion, Decision decision, String reason, String correctedName, Point correctedPosition) {}
    public record Manual(String name, String activityCode, Point position, String sourceReference) {}
    public record Published(UUID evidenceId, long evidenceVersion, UUID sourceId, long sourceVersion,
                            String name, String activityCode, Point position, Instant observedAt, String attribution) {}
    public record PublishedResult(UUID evidenceId, long evidenceVersion, UUID establishmentId) {}
    public record Publication(UUID receiptId, UUID commandId, UUID studyId, List<PublishedResult> establishments,
                              Instant committedAt) {}
    public record Result<T>(T value, boolean replayed) {}
}
