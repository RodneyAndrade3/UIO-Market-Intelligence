package ec.uio.evidence.application;

import ec.uio.evidence.application.EvidenceStore.Study;
import ec.uio.evidence.application.EvidenceStore.StoredBatch;
import ec.uio.evidence.application.StudyAuthorization.Access;
import ec.uio.evidence.application.StudyAuthorization.Authorized;
import ec.uio.evidence.application.StudyAuthorization.Operation;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.Records;
import ec.uio.evidence.domain.Records.Batch;
import ec.uio.evidence.domain.Records.Decision;
import ec.uio.evidence.domain.Records.Evidence;
import ec.uio.evidence.domain.Records.ImportRow;
import ec.uio.evidence.domain.Records.ImportState;
import ec.uio.evidence.domain.Records.Method;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationRejection;
import ec.uio.evidence.domain.Records.PublicationRow;
import ec.uio.evidence.domain.Records.PublicationState;
import ec.uio.evidence.domain.Records.Review;
import ec.uio.evidence.domain.Records.Rights;
import ec.uio.evidence.domain.Records.Source;
import ec.uio.evidence.domain.Records.SourceDetails;
import ec.uio.evidence.domain.Records.Use;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import net.sf.geographiclib.Geodesic;

import static ec.uio.evidence.domain.EvidenceProblem.conflict;
import static ec.uio.evidence.domain.EvidenceProblem.hidden;
import static ec.uio.evidence.domain.EvidenceProblem.invalid;

public final class EvidenceService {
    private final EvidenceStore store;
    private final StudyAuthorization authorization;
    private final Destination destination;
    private final Clock clock;

    public EvidenceService(EvidenceStore store, StudyAuthorization authorization, Destination destination, Clock clock) {
        this.store = store;
        this.authorization = authorization;
        this.destination = destination;
        this.clock = clock;
    }

    public Source register(Access access, UUID id, SourceDetails details, Rights rights) {
        require(id, details, rights);
        if (details.acquiredOn().isAfter(LocalDate.now(clock))) {
            throw invalid("Acquisition date cannot be in the future");
        }
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            var previous = records.source(id, 1);
            if (previous.isPresent()) {
                Source original = previous.orElseThrow();
                if (!original.details().equals(details) || !original.rights().equals(rights)) {
                    throw conflict("Source creation identifier was reused");
                }
                Source current = source(records, id);
                check(current, Use.DISPLAY);
                return current;
            }
            Source source = new Source(id, scope.studyId(), 1, details, rights, scope.owner(), clock.instant());
            records.add(source);
            return source;
        });
    }

    public Source rights(Access access, UUID id, int expectedVersion, Rights replacement) {
        require(replacement);
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Source current = source(records, id);
            if (current.version() != expectedVersion) {
                throw conflict("Source version changed");
            }
            Source revision = current.withRights(replacement, scope.owner(), clock.instant());
            records.add(revision);
            return revision;
        });
    }

    public List<UUID> visibleSources(Access access, List<UUID> ids) {
        if (ids.size() > 1000 || new HashSet<>(ids).size() != ids.size()
                || access.expected() == null) {
            throw invalid("Expected study revision and 0..1000 distinct source IDs required");
        }
        return inStudy(access, Operation.READ, (records, scope) -> {
            if (ids.isEmpty()) return List.of();
            var sources = records.currentSources(ids);
            var now = clock.instant();
            return sources.stream().filter(source -> source.rights().allows(Use.STORAGE, now)
                    && source.rights().allows(Use.DISPLAY, now)
                    && source.rights().allows(Use.REDISTRIBUTION, now)).map(Source::id).toList();
        });
    }

    public EvidenceView enter(Access access, UUID id, UUID sourceId, EvidenceValue value) {
        require(id, sourceId, value);
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Source source = source(records, sourceId);
            check(source, Use.STORAGE, Use.DISPLAY);
            var history = records.history(id);
            if (!history.isEmpty()) {
                Evidence initial = history.getFirst();
                if (!sourceId.equals(initial.sourceId()) || !value.equals(initial.value()) || initial.batchId() != null) {
                    throw conflict("Evidence creation identifier was reused");
                }
                return view(records, history.getLast(), history);
            }
            if (source.details().method() != Method.MANUAL) {
                throw invalid("Manual evidence requires a MANUAL source");
            }
            validateValue(value, source, scope);
            rejectDuplicate(records, value, source.details().observedOn(), null);
            Evidence evidence = initial(scope, id, source, null, value);
            records.add(evidence);
            return view(records, evidence, List.of(evidence));
        });
    }

    public record Item(UUID id, int version, EvidenceValue.Type type, Review review) {}
    public record Inbox(List<Item> items, boolean truncated) {}

    public AnalysisEvidence analysisEvidence(Access access) {
        if (access.expected() == null) throw invalid("Expected study revision is required");
        return inStudy(access, Operation.READ, (records, scope) -> AnalysisEvidence.from(records, clock));
    }

    public Inbox list(Access access) {
        return inStudy(access, Operation.READ, (records, scope) -> {
            var rows = records.current();
            var now = clock.instant();
            var items = rows.stream().limit(100)
                    .filter(row -> row.source().rights().allows(Use.STORAGE, now)
                            && row.source().rights().allows(Use.DISPLAY, now))
                    .map(Study.Current::evidence)
                    .map(item -> new Item(item.id(), item.version(), item.value().type(), item.review())).toList();
            return new Inbox(items, rows.size() > 100);
        });
    }

    public EvidenceView read(Access access, UUID id) {
        return inStudy(access, Operation.READ, (records, scope) -> {
            Evidence evidence = evidence(records, id);
            check(source(records, evidence.sourceId()), Use.STORAGE, Use.DISPLAY);
            return view(records, evidence, records.history(id));
        });
    }

    public void authorizeUse(Access access, UUID id, Use purpose) {
        require(purpose);
        inStudy(access, Operation.READ, (records, scope) -> {
            Evidence evidence = evidence(records, id);
            check(source(records, evidence.sourceId()), Use.STORAGE, purpose);
            if (evidence.review() != Review.VERIFIED) {
                throw conflict("Evidence must be verified");
            }
            return null;
        });
    }

    public EvidenceView review(Access access, UUID id, int expectedVersion, Decision decision, String reason,
                               EvidenceValue correction) {
        require(decision);
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Evidence current = evidence(records, id);
            Source source = source(records, current.sourceId());
            check(source, Use.STORAGE, Use.DISPLAY);
            if (current.version() != expectedVersion || records.evidencePending(id)) {
                throw conflict("Evidence version changed or publication is pending");
            }
            Evidence revision = current.decide(decision, correction, reason, scope.owner(), clock.instant());
            if (correction != null) {
                validateValue(correction, source, scope);
                rejectDuplicate(records, correction, current.observedOn(), id);
            }
            records.add(revision);
            return view(records, revision, records.history(id));
        });
    }

    public Batch prepare(Access access, UUID id, UUID sourceId, EvidenceValue.Type type, byte[] csv) {
        require(id, sourceId, type);
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Source source = source(records, sourceId);
            check(source, Use.STORAGE, Use.DISPLAY);
            if (source.details().method() != Method.CSV) {
                throw invalid("Import requires a CSV source");
            }
            if (csv == null || csv.length > CsvPreparation.MAX_BYTES) {
                CsvPreparation.parse(type, csv);
            }
            String digest = digest(csv);
            var previous = records.batch(id);
            if (previous.isPresent()) {
                StoredBatch saved = previous.orElseThrow();
                if (!saved.digest().equals(digest) || !saved.batch().sourceId().equals(sourceId)
                        || saved.batch().type() != type) {
                    throw conflict("Import identifier was reused");
                }
                return saved.batch();
            }
            var keys = new HashSet<String>();
            List<ImportRow> rows = CsvPreparation.parse(type, csv).stream()
                    .map(row -> checkRow(records, source, scope, keys, row)).toList();
            ImportState state = rows.stream().anyMatch(row -> row.error() != null)
                    ? ImportState.INVALID : ImportState.PREPARED;
            Batch batch = new Batch(id, scope.studyId(), sourceId, source.version(), type, state, rows, List.of(),
                    scope.owner(), clock.instant(), null, null);
            records.add(new StoredBatch(batch, digest));
            return batch;
        });
    }

    public Batch readBatch(Access access, UUID id) {
        return inStudy(access, Operation.READ, (records, scope) -> {
            Batch batch = batch(records, id);
            check(source(records, batch.sourceId()), Use.STORAGE, Use.DISPLAY);
            return batch;
        });
    }

    public Batch confirmImport(Access access, UUID id, boolean confirmed) {
        if (!confirmed) {
            throw invalid("Explicit owner confirmation is required");
        }
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Batch batch = batch(records, id);
            Source current = source(records, batch.sourceId());
            check(current, Use.STORAGE, Use.DISPLAY);
            if (batch.state() == ImportState.CONFIRMED) {
                return batch;
            }
            if (batch.state() != ImportState.PREPARED) {
                throw conflict("Import has row errors");
            }
            Source original = records.source(batch.sourceId(), batch.sourceVersion()).orElseThrow();
            var ids = new ArrayList<UUID>();
            for (ImportRow row : batch.rows()) {
                validateValue(row.value(), original, scope);
                rejectDuplicate(records, row.value(), original.details().observedOn(), null);
                UUID evidenceId = UUID.randomUUID();
                records.add(initial(scope, evidenceId, original, batch.id(), row.value()));
                ids.add(evidenceId);
            }
            Batch imported = batch.confirm(ids, scope.owner(), clock.instant());
            records.confirm(imported);
            return imported;
        });
    }

    public PublicationView requestPublication(Access access, UUID commandId, UUID targetId, boolean importBatch) {
        require(commandId, targetId);
        Publication saved = inStudy(access, Operation.WRITE, (records, scope) -> {
            var existing = records.publication(commandId);
            if (existing.isPresent()) {
                Publication previous = existing.orElseThrow();
                boolean wasBatch = previous.rows().getFirst().evidence().batchId() != null;
                if (!targetId.equals(previous.targetId()) || importBatch != wasBatch) {
                    throw conflict("Publication command identifier was reused");
                }
                checkPublication(records, previous);
                return previous;
            }
            List<Evidence> items = importBatch
                    ? confirmedBatch(records, targetId).evidenceIds().stream().map(id -> evidence(records, id)).toList()
                    : List.of(evidence(records, targetId));
            List<PublicationRow> rows = items.stream().map(item -> publicationRow(records, item, importBatch, scope))
                    .toList();
            var versions = items.stream().map(item -> new EvidenceStore.PublicationVersion(item.id(), item.version()))
                    .toList();
            if (records.alreadyQueued(targetId, versions)) {
                throw conflict("Publication already has a command identifier for these revisions");
            }
            Publication pending = new Publication(commandId, scope.studyId(), targetId, items.getFirst().value().type(),
                    scope.revision(), scope.owner(), clock.instant(), rows, null, null);
            records.add(pending);
            return pending;
        });
        return status(saved);
    }

    public PublicationView retryPublication(Access access, UUID commandId) {
        return inStudy(access, Operation.WRITE, (records, scope) -> {
            Publication saved = publication(records, commandId);
            checkPublication(records, saved);
            if (saved.state() != PublicationState.PENDING) {
                return status(saved);
            }
            if (!saved.fence().equals(scope.revision())) {
                throw conflict("Study revision changed while publication was pending");
            }
            Publication outcome = switch (destination.apply(saved, access.actor())) {
                case Destination.Applied applied when saved.matches(applied.receipt()) -> saved.confirm(applied.receipt());
                case Destination.Rejected rejected ->
                    saved.reject(new PublicationRejection(rejected.code(), clock.instant()));
                default -> saved;
            };
            if (outcome != saved) {
                records.recordOutcome(outcome);
            }
            return status(outcome);
        });
    }

    public PublicationView readPublication(Access access, UUID commandId) {
        return inStudy(access, Operation.READ, (records, scope) -> {
            Publication saved = publication(records, commandId);
            for (PublicationRow row : saved.rows()) {
                check(source(records, row.source().id()), Use.STORAGE, Use.DISPLAY);
            }
            return status(saved);
        });
    }

    private PublicationRow publicationRow(Study records, Evidence item, boolean batch, Authorized scope) {
        Source current = source(records, item.sourceId());
        checkPublicationRights(current, item.value().type());
        if (item.review() != Review.VERIFIED || (item.batchId() != null) != batch) {
            throw conflict("Verify all evidence and publish imports as a whole batch");
        }
        Source provenance = records.source(item.sourceId(), item.sourceVersion()).orElseThrow();
        validateValue(item.value(), provenance, scope);
        return new PublicationRow(item, provenance, current.version());
    }

    private void checkPublicationRights(Source source, EvidenceValue.Type type) {
        check(source, Use.STORAGE, Use.REDISTRIBUTION);
        if (type != EvidenceValue.Type.ESTABLISHMENT) {
            check(source, Use.DISPLAY);
        }
    }

    private void checkPublication(Study records, Publication publication) {
        for (PublicationRow row : publication.rows()) {
            checkPublicationRights(source(records, row.source().id()), publication.type());
        }
    }

    private ImportRow checkRow(Study records, Source source, Authorized scope, HashSet<String> keys, ImportRow row) {
        if (row.error() != null) {
            return row;
        }
        try {
            validateValue(row.value(), source, scope);
            String key = row.value().fingerprint(source.details().observedOn());
            if (!keys.add(key) || records.duplicate(row.value().type(), key, null)) {
                return row.withError("Duplicate evidence");
            }
            return row;
        } catch (EvidenceProblem error) {
            return row.withError(error.getMessage());
        }
    }

    private static void validateValue(EvidenceValue value, Source source, Authorized scope) {
        Records.validateDate(value, source.details().observedOn());
        var establishment = value.establishment();
        if (establishment == null) {
            return;
        }
        if (establishment.name().length() > 200 || source.details().attribution().length() > 500) {
            throw invalid("Establishment name is limited to 200 characters and attribution to 500");
        }
        if (!establishment.activity().equals(scope.activityCode())) {
            throw invalid("Establishment activity must match the study");
        }
        if (establishment.latitude() != null) {
            var area = scope.area();
            double distance = Geodesic.WGS84.Inverse(area.latitude(), area.longitude(),
                    establishment.latitude().doubleValue(), establishment.longitude().doubleValue()).s12;
            if (distance > area.radiusMeters()) {
                throw invalid("Establishment coordinates are outside the authorized study area");
            }
        }
    }

    private static void rejectDuplicate(Study records, EvidenceValue value, LocalDate observedOn, UUID except) {
        if (records.duplicate(value.type(), value.fingerprint(observedOn), except)) {
            throw conflict("Duplicate evidence");
        }
    }

    private Evidence initial(Authorized scope, UUID id, Source source, UUID batchId, EvidenceValue value) {
        return new Evidence(id, scope.studyId(), source.id(), source.version(), batchId, 1, Review.PENDING, value,
                source.details().observedOn(), scope.owner(), clock.instant(), "Entered");
    }

    private EvidenceView view(Study records, Evidence item, List<Evidence> history) {
        Source current = source(records, item.sourceId());
        Source provenance = records.source(item.sourceId(), item.sourceVersion()).orElseThrow();
        return new EvidenceView(item, provenance, current.rights(), item.isStale(LocalDate.now(clock)), history);
    }

    private static PublicationView status(Publication saved) {
        return new PublicationView(saved.commandId(), saved.targetId(), saved.type(), saved.state(),
                saved.requestedAt(), saved.receipt(), saved.rejection());
    }

    private static Batch confirmedBatch(Study records, UUID id) {
        Batch batch = batch(records, id);
        if (batch.state() != ImportState.CONFIRMED) {
            throw conflict("Import has not been confirmed");
        }
        return batch;
    }

    private static Batch batch(Study records, UUID id) {
        return records.batch(id).orElseThrow(EvidenceProblem::hidden).batch();
    }

    private static Source source(Study records, UUID id) {
        return records.source(id).orElseThrow(EvidenceProblem::hidden);
    }

    private static Evidence evidence(Study records, UUID id) {
        return records.evidence(id).orElseThrow(EvidenceProblem::hidden);
    }

    private static Publication publication(Study records, UUID id) {
        return records.publication(id).orElseThrow(EvidenceProblem::hidden);
    }

    private void check(Source source, Use... purposes) {
        for (Use use : purposes) {
            if (!source.rights().allows(use, clock.instant())) {
                throw new EvidenceProblem(EvidenceProblem.Kind.DENIED, "Current source rights deny " + use);
            }
        }
    }

    private <T> T inStudy(Access access, Operation operation, BiFunction<Study, Authorized, T> work) {
        if (access == null || access.studyId() == null || access.actor() == null || access.actor().accountId() == null
                || access.actor().roles() == null || !access.actor().roles().contains("STUDY_OWNER")) {
            throw hidden();
        }
        if (operation == Operation.WRITE && access.expected() == null) {
            throw invalid("Expected study revision is required");
        }
        return store.inStudy(access.studyId(), records -> {
            Authorized allowed = authorization.resolve(access, operation);
            if (allowed == null || !access.studyId().equals(allowed.studyId())
                    || !access.actor().accountId().equals(allowed.owner())) {
                throw hidden();
            }
            if (access.expected() != null && !access.expected().equals(allowed.revision())) {
                throw conflict("Study revision changed");
            }
            return work.apply(records, allowed);
        });
    }

    private static void require(Object... values) {
        for (Object value : values) {
            if (Objects.isNull(value)) {
                throw invalid("Required request field is missing");
            }
        }
    }

    private static String digest(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    public record EvidenceView(Evidence current, Source provenance, Rights currentRights, boolean stale,
                               List<Evidence> history) { }

    public record PublicationView(UUID commandId, UUID targetId, EvidenceValue.Type type, PublicationState state,
                                  java.time.Instant requestedAt, Records.Receipt receipt,
                                  PublicationRejection rejection) { }
}
