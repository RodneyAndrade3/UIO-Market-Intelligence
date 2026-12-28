package ec.uio.evidence.adapters.out;

import ec.uio.evidence.application.EvidenceStore;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue.Type;
import ec.uio.evidence.domain.Records.Batch;
import ec.uio.evidence.domain.Records.Evidence;
import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.PublicationRejection;
import ec.uio.evidence.domain.Records.Receipt;
import ec.uio.evidence.domain.Records.Review;
import ec.uio.evidence.domain.Records.Source;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

public final class JdbcEvidenceStore implements EvidenceStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;

    public JdbcEvidenceStore(JdbcTemplate jdbc, TransactionTemplate transactions, JsonMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    @Override
    public <T> T inStudy(UUID studyId, Function<Study, T> work) {
        try {
            return transactions.execute(status -> {
                jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, 0))", rows -> { }, studyId.toString());
                return work.apply(new JdbcStudy(studyId));
            });
        } catch (DataIntegrityViolationException collision) {
            throw EvidenceProblem.conflict("Evidence identifier or fingerprint conflicts with an existing record");
        }
    }

    private final class JdbcStudy implements Study {
        private final UUID studyId;

        private JdbcStudy(UUID studyId) {
            this.studyId = studyId;
        }

        @Override
        public Optional<Source> source(UUID id) {
            return jdbc.query("""
                    select document from evidence.source_version where study_id = ? and source_id = ?
                    order by version desc limit 1
                    """, (row, index) -> read(row.getString(1), Source.class), studyId, id).stream().findFirst();
        }

        @Override
        public List<Source> currentSources(List<UUID> ids) {
            return JdbcClient.create(jdbc).sql("""
                    select distinct on (source_id) document from evidence.source_version
                    where study_id = :study and source_id in (:ids)
                    order by source_id, version desc
                    """).param("study", studyId).param("ids", ids)
                    .query((row, index) -> read(row.getString(1), Source.class)).list();
        }

        @Override
        public Optional<Source> source(UUID id, int version) {
            return jdbc.query("""
                    select document from evidence.source_version where study_id = ? and source_id = ? and version = ?
                    """, (row, index) -> read(row.getString(1), Source.class), studyId, id, version).stream().findFirst();
        }

        @Override
        public void add(Source source) {
            jdbc.update("insert into evidence.source_version values (?, ?, ?, ?::jsonb)",
                    studyId, source.id(), source.version(), json.writeValueAsString(source));
        }

        @Override
        public List<Current> current() {
            return jdbc.query("""
                    select r.document, src.document from evidence.current_key k
                    join evidence.revision r using (study_id, id, version)
                    cross join lateral (
                      select document from evidence.source_version s
                      where s.study_id = r.study_id and s.source_id = r.source_id
                      order by s.version desc limit 1
                    ) src
                    where k.study_id = ? and k.type in ('PRICE', 'SUPPLIER')
                      and r.document->>'review' <> 'DISCARDED'
                    order by (r.document->>'review' = 'PENDING') desc, k.id limit 101
                    """, (row, index) -> new Current(read(row.getString(1), Evidence.class),
                            read(row.getString(2), Source.class)), studyId);
        }

        @Override
        public List<Current> verifiedForAnalysis() {
            return jdbc.query("""
                    select r.document, src.document from evidence.current_key k
                    join evidence.revision r using (study_id, id, version)
                    cross join lateral (
                      select document from evidence.source_version s
                      where s.study_id = r.study_id and s.source_id = r.source_id
                      order by s.version desc limit 1
                    ) src
                    where k.study_id = ? and r.document->>'review' = 'VERIFIED'
                    order by k.id limit 1001
                    """, (row, index) -> new Current(read(row.getString(1), Evidence.class),
                            read(row.getString(2), Source.class)), studyId);
        }

        @Override
        public long analysisVersion(List<Current> visible) {
            // Immutable references, in evidence-ID order. Rights changes, expiry and
            // withdrawals can remove members even without a new evidence revision.
            var members = visible.stream().map(row -> List.of(row.evidence().id(), row.evidence().version(),
                    row.source().id(), row.source().version())).toList();
            return jdbc.queryForObject("""
                    insert into evidence.analysis_revision as a(study_id, version, members)
                    values (?, ?, cast(? as jsonb))
                    on conflict (study_id) do update set
                      version = a.version + case when a.members = excluded.members then 0 else 1 end,
                      members = excluded.members
                    returning version
                    """, Long.class, studyId, members.isEmpty() ? 0 : 1, json.writeValueAsString(members));
        }

        @Override
        public Optional<Evidence> evidence(UUID id) {
            return jdbc.query("""
                    select r.document from evidence.revision r join evidence.current_key k using (study_id, id, version)
                    where r.study_id = ? and r.id = ?
                    """, (row, index) -> read(row.getString(1), Evidence.class), studyId, id).stream().findFirst();
        }

        @Override
        public List<Evidence> history(UUID id) {
            return jdbc.query("select document from evidence.revision where study_id = ? and id = ? order by version",
                    (row, index) -> read(row.getString(1), Evidence.class), studyId, id);
        }

        @Override
        public void add(Evidence evidence) {
            jdbc.update("insert into evidence.revision values (?, ?, ?, ?, ?, ?, ?::jsonb)",
                    studyId, evidence.id(), evidence.version(), evidence.sourceId(), evidence.sourceVersion(),
                    evidence.batchId(), json.writeValueAsString(evidence));
            String key = evidence.review() == Review.DISCARDED ? null
                    : evidence.value().fingerprint(evidence.observedOn());
            jdbc.update("""
                    insert into evidence.current_key values (?, ?, ?, ?, ?)
                    on conflict (study_id, id) do update set version = excluded.version,
                    fingerprint = excluded.fingerprint
                    """, studyId, evidence.id(), evidence.version(), evidence.value().type().name(), key);
        }

        @Override
        public boolean duplicate(Type type, String fingerprint, UUID except) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists(select 1 from evidence.current_key
                    where study_id = ? and type = ? and fingerprint = ? and id is distinct from ?::uuid)
                    """, Boolean.class, studyId, type.name(), fingerprint, except));
        }

        @Override
        public Optional<StoredBatch> batch(UUID id) {
            return jdbc.query("select document, digest from evidence.import_batch where study_id = ? and id = ?",
                    (row, index) -> new StoredBatch(read(row.getString(1), Batch.class), row.getString(2)), studyId, id)
                    .stream().findFirst();
        }

        @Override
        public void add(StoredBatch batch) {
            Batch value = batch.batch();
            jdbc.update("insert into evidence.import_batch values (?, ?, ?, ?, ?, ?::jsonb)",
                    studyId, value.id(), value.sourceId(), value.sourceVersion(), batch.digest(),
                    json.writeValueAsString(value));
        }

        @Override
        public void confirm(Batch batch) {
            jdbc.update("update evidence.import_batch set document = ?::jsonb where study_id = ? and id = ?",
                    json.writeValueAsString(batch), studyId, batch.id());
        }

        @Override
        public Optional<Publication> publication(UUID commandId) {
            return jdbc.query("""
                    select request, receipt, rejection from evidence.publication where study_id = ? and command_id = ?
                    """,
                    (row, index) -> {
                        Publication request = read(row.getString(1), Publication.class);
                        String receipt = row.getString(2);
                        String rejection = row.getString(3);
                        if (rejection != null) {
                            return request.reject(read(rejection, PublicationRejection.class));
                        }
                        return receipt == null ? request : request.confirm(read(receipt, Receipt.class));
                    }, studyId, commandId).stream().findFirst();
        }

        @Override
        public boolean alreadyQueued(UUID targetId, List<PublicationVersion> versions) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists(
                        select 1 from evidence.publication p
                        where p.study_id = ? and p.target_id = ?
                        and (p.rejection is null or not exists (
                            select 1 from evidence.publication_item previous
                            where previous.study_id = p.study_id and previous.command_id = p.command_id
                            and not exists (
                                select 1 from jsonb_to_recordset(?::jsonb) as candidate(id uuid, version integer)
                                where candidate.id = previous.evidence_id and candidate.version = previous.version
                            )
                        ))
                    )
                    """, Boolean.class, studyId, targetId, json.writeValueAsString(versions)));
        }

        @Override
        public boolean evidencePending(UUID evidenceId) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists(select 1 from evidence.publication_item join evidence.publication using (study_id, command_id)
                    where study_id = ? and evidence_id = ? and receipt is null and rejection is null)
                    """, Boolean.class, studyId, evidenceId));
        }

        @Override
        public void add(Publication publication) {
            jdbc.update("insert into evidence.publication (command_id, study_id, target_id, request) values (?, ?, ?, ?::jsonb)",
                    publication.commandId(), studyId, publication.targetId(), json.writeValueAsString(publication));
            for (var row : publication.rows()) {
                jdbc.update("insert into evidence.publication_item values (?, ?, ?, ?)",
                        studyId, row.evidence().id(), row.evidence().version(), publication.commandId());
            }
        }

        @Override
        public void recordOutcome(Publication publication) {
            jdbc.update("""
                    update evidence.publication set receipt = ?::jsonb, rejection = ?::jsonb
                    where study_id = ? and command_id = ?
                    """, publication.receipt() == null ? null : json.writeValueAsString(publication.receipt()),
                    publication.rejection() == null ? null : json.writeValueAsString(publication.rejection()),
                    studyId, publication.commandId());
        }
    }

    private <T> T read(String document, Class<T> type) {
        return json.readValue(document, type);
    }

}
