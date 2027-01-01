package ec.uio.geography.application;

import static ec.uio.geography.domain.Geography.Problem.INVALID;
import static ec.uio.geography.domain.Geography.Problem.LIMIT;
import static ec.uio.geography.domain.Geography.Problem.NOT_FOUND;
import static ec.uio.geography.domain.Geography.Problem.STALE;

import ec.uio.geography.domain.Geography.Access;
import ec.uio.geography.domain.Geography.Coverage;
import ec.uio.geography.domain.Geography.Decision;
import ec.uio.geography.domain.Geography.Discovery;
import ec.uio.geography.domain.Geography.Establishment;
import ec.uio.geography.domain.Geography.Kind;
import ec.uio.geography.domain.Geography.Manual;
import ec.uio.geography.domain.Geography.Match;
import ec.uio.geography.domain.Geography.Outcome;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Publication;
import ec.uio.geography.domain.Geography.Published;
import ec.uio.geography.domain.Geography.PublishedResult;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Rejection;
import ec.uio.geography.domain.Geography.Result;
import ec.uio.geography.domain.Geography.Review;
import ec.uio.geography.domain.Geography.Scope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class GeographyUseCases {
    private static final int CANDIDATE_LIMIT = 50;
    private static final int STUDY_QUERY_LIMIT = 20;
    private static final int OWNER_QUERY_LIMIT = 40;
    private static final Set<String> CONTEXT_CATEGORIES = Set.of("university", "transit_station");
    private final StudyAuthorizer authorizer;
    private final GeographyStore store;
    private final GeographicSource source;
    private final StudySource studySource;
    private final SpatialQueries spatial;

    public GeographyUseCases(StudyAuthorizer authorizer, GeographyStore store, GeographicSource source,
                             SpatialQueries spatial, StudySource studySource) {
        this.authorizer = authorizer;
        this.store = store;
        this.source = source;
        this.spatial = spatial;
        this.studySource = studySource;
    }

    public Scope scope(Access access) {
        return authorizer.resolve(access, false);
    }

    public Result<Discovery> discover(Access access, String key, Query query) {
        return write(access, "discover", key, query, Discovery.class, scope -> {
            if (query.radiusM() < 100 || query.radiusM() > 3000 || query.center() == null) {
                throw new Rejection(INVALID, "INVALID_SEARCH_AREA");
            }
            validateScope(scope, query.activityCode(), query.center(), query.radiusM());
            Instant now = Instant.now();
            Instant day = now.truncatedTo(ChronoUnit.DAYS);
            if (store.countDiscoveries(scope.ownerId(), scope.studyId(), day) >= STUDY_QUERY_LIMIT
                    || store.countDiscoveries(scope.ownerId(), null, day) >= OWNER_QUERY_LIMIT) {
                throw new Rejection(LIMIT, "GEOGRAPHIC_QUERY_LIMIT");
            }
            if (!scope.synthetic()) {
                var nearby = nearby(scope, query, now);
                store.saveDiscovery(scope.ownerId(), nearby);
                return nearby;
            }
            var result = discover(scope, query, now);
            store.saveDiscovery(scope.ownerId(), result);
            for (Match match : result.matches()) {
                store.insertCandidate(new Establishment(match.establishmentId(), scope.studyId(), 1, match.name(),
                        match.category(), match.position(), "SYNTHETIC_DISCOVERY",
                        result.source().dataset() + "/" + match.featureId(), result.source().attribution(),
                        result.retrievedAt(), Decision.PENDING, null, null, null));
            }
            return result;
        });
    }

    private Discovery nearby(Scope scope, Query query, Instant now) {
        var batch = studySource.query(query);
        var sourceInfo = batch.source();
        var candidates = batch.features().stream().map(feature -> {
            var place = feature.place();
            UUID id = stableId(scope.studyId(), "overture/" + place.featureId());
            return new Establishment(id, scope.studyId(), 1, place.name(), place.category(), place.position(),
                    "OVERTURE_DISCOVERY", "places/" + sourceInfo.release() + "/" + place.featureId(),
                    feature.attribution(), now, Decision.PENDING, null, null, null);
        }).toList();
        var rows = store.nearby(scope.studyId(), query, candidates);
        record Identity(String name, String category, Point position) {}
        var seen = new HashSet<Identity>();
        var matches = new ArrayList<Match>();
        int duplicates = batch.duplicates();
        int competitors = 0;
        for (var row : rows) {
            var place = row.place();
            if (!seen.add(new Identity(place.name().toLowerCase(Locale.ROOT), place.category(), place.position()))) {
                duplicates++;
                continue;
            }
            if (matches.size() >= CANDIDATE_LIMIT) continue;
            if (row.imported()) store.insertCandidate(place);
            var kind = place.category().equals(query.activityCode()) ? Kind.COMPETITOR : Kind.CONTEXT;
            if (kind == Kind.COMPETITOR) competitors++;
            String featureId = "OVERTURE_DISCOVERY".equals(place.origin())
                    ? place.sourceReference().substring(place.sourceReference().lastIndexOf('/') + 1)
                    : place.id().toString();
            matches.add(new Match(place.id(), featureId, place.name(), place.category(), kind,
                    place.position(), row.distanceM()));
        }
        int extra = seen.size() - matches.size();
        String limitation = batch.limitation();
        if (limitation == null && extra > 0) limitation = "CANDIDATE_LIMIT";
        var coverage = new Coverage(seen.size() + duplicates + batch.invalid(), seen.size(), competitors,
                matches.size() - competitors, 0, duplicates, 0, 0, extra, 0, 0,
                CANDIDATE_LIMIT, STUDY_QUERY_LIMIT, OWNER_QUERY_LIMIT, 2, limitation);
        Outcome outcome = batch.failed() && matches.isEmpty() ? Outcome.FAILED : limitation != null
                ? Outcome.PARTIAL : matches.isEmpty() ? Outcome.EMPTY : Outcome.SUCCEEDED;
        return new Discovery(UUID.randomUUID(), scope.studyId(), scope.revision(), query, outcome,
                sourceInfo, now, coverage, List.copyOf(matches));
    }

    private Discovery discover(Scope scope, Query query, Instant now) {
        var batch = source.query(query);
        var provenance = source.description();
        var seen = new HashSet<String>();
        var matches = new ArrayList<Match>();
        int missing = 0;
        int duplicates = 0;
        int outside = 0;
        int excluded = 0;
        for (var place : batch.places()) {
            if (!seen.add(place.featureId())) {
                duplicates++;
                continue;
            }
            if (place.position() == null) {
                missing++;
                continue;
            }
            Kind kind;
            if (place.category().equals(query.activityCode())) {
                kind = Kind.COMPETITOR;
            } else if (CONTEXT_CATEGORIES.contains(place.category())) {
                kind = Kind.CONTEXT;
            } else {
                excluded++;
                continue;
            }
            double distance = spatial.distance(query.center(), place.position());
            if (distance > query.radiusM()) {
                outside++;
                continue;
            }
            UUID id = stableId(scope.studyId(), provenance.provider() + "/" + provenance.dataset() + "/" + place.featureId());
            matches.add(new Match(id, place.featureId(), place.name(), place.category(), kind, place.position(), distance));
        }
        matches.sort(Comparator.comparingDouble(Match::distanceM).thenComparing(Match::featureId));
        int truncated = Math.max(0, matches.size() - CANDIDATE_LIMIT);
        List<Match> retained = List.copyOf(matches.subList(0, matches.size() - truncated));
        int competitors = (int) retained.stream().filter(match -> match.kind() == Kind.COMPETITOR).count();
        String limitation = batch.limitation();
        if (limitation == null && missing > 0) limitation = "MISSING_COORDINATES";
        if (limitation == null && truncated > 0) limitation = "CANDIDATE_LIMIT";
        Outcome outcome = batch.failed() ? Outcome.FAILED : limitation != null ? Outcome.PARTIAL
                : retained.isEmpty() ? Outcome.EMPTY : Outcome.SUCCEEDED;
        var coverage = new Coverage(batch.places().size(), seen.size() - missing, competitors, retained.size() - competitors, missing,
                duplicates, outside, excluded, truncated, 0, 0, CANDIDATE_LIMIT, STUDY_QUERY_LIMIT,
                OWNER_QUERY_LIMIT, 1, limitation);
        return new Discovery(UUID.randomUUID(), scope.studyId(), scope.revision(), query, outcome,
                provenance, now, coverage, retained);
    }

    public Discovery getDiscovery(Access access, UUID id) {
        Scope scope = scope(access);
        Discovery result = store.discovery(scope.studyId(), id)
                .orElseThrow(GeographyUseCases::notFound);
        if (!scope.revision().equals(result.revision())) throw new Rejection(STALE, "STALE_STUDY_SCOPE");
        return result;
    }

    public record Locations(List<Establishment> items, boolean truncated) {}

    public Locations listEstablishments(Access access) {
        Scope scope = scope(access);
        var rows = store.latest(scope.studyId(), scope.activityCode());
        return new Locations(rows.stream().limit(100).toList(), rows.size() > 100);
    }

    public Establishment getEstablishment(Access access, UUID id) {
        return establishment(scope(access), id);
    }

    public List<UUID> activeEstablishments(Access access, List<UUID> ids) {
        return store.activeEstablishments(scope(access), ids);
    }

    public Result<Establishment> addManual(Access access, String key, Manual input) {
        return write(access, "manual", key, input, Establishment.class, scope -> {
            String name = required(input.name(), 200);
            String reference = required(input.sourceReference(), 500);
            validateScope(scope, input.activityCode(), input.position(), 0);
            var result = new Establishment(UUID.randomUUID(), scope.studyId(), 1, name, input.activityCode(),
                    input.position(), "MANUAL", reference, "Owner-provided", Instant.now(),
                    Decision.PENDING, null, null, null);
            store.appendEstablishment(result);
            return result;
        });
    }

    public Result<Establishment> review(Access access, UUID id, String key, Review review) {
        return write(access, "review", key, List.of(id, review), Establishment.class, scope -> {
            var current = establishment(scope, id);
            if (current.version() != review.expectedVersion()) throw new Rejection(STALE, "STALE_ESTABLISHMENT");
            String reason = required(review.reason(), 500);
            Decision decision = review.decision();
            if (decision == null || decision == Decision.PENDING
                    || (decision == Decision.CORRECTED) != (review.correctedName() != null || review.correctedPosition() != null)) {
                throw new Rejection(INVALID, "INVALID_REVIEW");
            }
            String name = review.correctedName() == null ? current.name() : required(review.correctedName(), 200);
            Point position = review.correctedPosition() == null ? current.position() : review.correctedPosition();
            if (review.correctedPosition() != null) validateScope(scope, scope.activityCode(), position, 0);
            var updated = new Establishment(id, scope.studyId(), current.version() + 1, name, current.category(), position,
                    current.origin(), current.sourceReference(), current.attribution(), current.observedAt(), decision,
                    reason, scope.ownerId(), Instant.now());
            store.appendEstablishment(updated);
            return updated;
        });
    }

    public Publication publish(Access access, UUID command, List<Published> items) {
        return write(access, "publish", command.toString(), items, Publication.class, scope -> {
            if (items.isEmpty() || items.size() > CANDIDATE_LIMIT) throw new Rejection(INVALID, "INVALID_BATCH_SIZE");
            var evidence = new HashSet<UUID>();
            var results = new ArrayList<PublishedResult>();
            Instant now = Instant.now();
            for (var item : items) {
                if (!evidence.add(item.evidenceId()) || item.evidenceVersion() < 1 || item.sourceVersion() < 1) {
                    throw new Rejection(INVALID, "INVALID_EVIDENCE_REVISION");
                }
                String name = required(item.name(), 200);
                String attribution = required(item.attribution(), 500);
                validateScope(scope, item.activityCode(), item.position(), 0);
                UUID id = stableId(scope.studyId(), "evidence/" + item.evidenceId());
                if (store.savePublicationItem(scope.studyId(), id, item)) {
                    long nextVersion = store.establishment(scope.studyId(), id).map(Establishment::version).orElse(0L) + 1;
                    store.appendEstablishment(new Establishment(id, scope.studyId(), nextVersion, name,
                            item.activityCode(), item.position(), "PUBLISHED_EVIDENCE",
                            item.sourceId() + "@" + item.sourceVersion(), attribution, item.observedAt(),
                            Decision.ACCEPTED, "Approved in MS-04", null, null));
                }
                results.add(new PublishedResult(item.evidenceId(), item.evidenceVersion(), id));
            }
            return new Publication(UUID.randomUUID(), command, scope.studyId(), List.copyOf(results), now);
        }).value();
    }

    private <T> Result<T> write(Access access, String operation, String key, Object payload, Class<T> type,
                                Function<Scope, T> action) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new Rejection(INVALID, "INVALID_IDEMPOTENCY_KEY");
        }
        Scope scope = authorizer.resolve(access, true);
        return store.write(scope.ownerId(), () -> {
            Object request = List.of(scope.revision(), payload);
            var replay = store.replay(scope.ownerId(), scope.studyId(), operation, key, request, type);
            if (replay.isPresent()) {
                authorizer.resolve(access, true);
                return new Result<>(replay.get(), true);
            }
            T result = action.apply(scope);
            authorizer.resolve(access, true);
            store.remember(scope.ownerId(), scope.studyId(), operation, key, request, result);
            return new Result<>(result, false);
        });
    }

    private void validateScope(Scope scope, String activityCode, Point point, int radius) {
        if (!scope.activityCode().equals(activityCode)
                || (point != null && spatial.distance(scope.center(), point) + radius > scope.maxRadiusM())) {
            throw new Rejection(INVALID, "OUTSIDE_AUTHORIZED_SCOPE");
        }
    }

    private Establishment establishment(Scope scope, UUID id) {
        return store.establishment(scope.studyId(), id).orElseThrow(GeographyUseCases::notFound);
    }

    private static Rejection notFound() { return new Rejection(NOT_FOUND, "PRIVATE_RESOURCE_NOT_FOUND"); }

    private static String required(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max || value.indexOf(0) >= 0) {
            throw new Rejection(INVALID, "INVALID_ESTABLISHMENT_FIELDS");
        }
        return value.strip();
    }

    private static UUID stableId(UUID study, String sourceId) {
        return UUID.nameUUIDFromBytes((study + "/" + sourceId).getBytes(StandardCharsets.UTF_8));
    }
}
