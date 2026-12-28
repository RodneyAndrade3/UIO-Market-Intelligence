package ec.uio.evidence.application;

import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.Batch;
import ec.uio.evidence.domain.Records.Evidence;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.Source;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public interface EvidenceStore {
    <T> T inStudy(UUID studyId, Function<Study, T> work);

    interface Study {
        Optional<Source> source(UUID id);
        List<Source> currentSources(List<UUID> ids);
        Optional<Source> source(UUID id, int version);
        void add(Source source);
        record Current(Evidence evidence, Source source) {}
        List<Current> current();
        List<Current> verifiedForAnalysis();
        long analysisVersion(List<Current> visible);
        Optional<Evidence> evidence(UUID id);
        List<Evidence> history(UUID id);
        void add(Evidence evidence);
        boolean duplicate(Type type, String fingerprint, UUID except);
        Optional<StoredBatch> batch(UUID id);
        void add(StoredBatch batch);
        void confirm(Batch batch);
        Optional<Publication> publication(UUID commandId);
        boolean alreadyQueued(UUID targetId, List<PublicationVersion> versions);
        boolean evidencePending(UUID evidenceId);
        void add(Publication publication);
        void recordOutcome(Publication publication);
    }

    record StoredBatch(Batch batch, String digest) { }

    record PublicationVersion(UUID id, int version) { }
}
