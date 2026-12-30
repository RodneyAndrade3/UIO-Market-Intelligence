package ec.uio.suppliers.adapters.out;

import ec.uio.suppliers.application.SupplierStore;
import ec.uio.suppliers.domain.Catalog.Entry;
import ec.uio.suppliers.domain.Offer;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Repository
public class JdbcSupplierStore implements SupplierStore {
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    public JdbcSupplierStore(JdbcClient jdbc, PlatformTransactionManager manager, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(10);
        this.json = json;
    }

    @Override
    public <T> T write(UUID study, Supplier<T> work) {
        return transaction.execute(status -> {
            jdbc.sql("INSERT INTO suppliers.study_lock VALUES (?) ON CONFLICT DO NOTHING").param(study).update();
            jdbc.sql("SELECT study_id FROM suppliers.study_lock WHERE study_id = ? FOR UPDATE")
                    .param(study).query(UUID.class).single();
            return work.get();
        });
    }

    @Override
    public Optional<Delivery> delivery(UUID study, UUID commandId) {
        return jdbc.sql("""
                SELECT request_hash, receipt FROM suppliers.publication WHERE study_id = ? AND command_id = ?
                """).param(study).param(commandId).query((row, i) -> new Delivery(row.getString("request_hash"),
                        json.readValue(row.getString("receipt"), Receipt.class))).optional();
    }

    @Override
    public void save(Delivery delivery) {
        Receipt receipt = delivery.receipt();
        jdbc.sql("""
                INSERT INTO suppliers.publication (study_id, command_id, request_hash, receipt)
                VALUES (?, ?, ?, CAST(? AS jsonb))
                """).param(receipt.studyId()).param(receipt.commandId()).param(delivery.hash())
                .param(json.writeValueAsString(receipt)).update();
    }

    @Override
    public void append(UUID study, Entry entry) {
        var offer = entry.offer();
        jdbc.sql("""
                INSERT INTO suppliers.quote_revision (study_id, evidence_id, evidence_version, supplier_id, offer)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                """).param(study).param(offer.evidenceId()).param(offer.evidenceVersion()).param(entry.supplierId())
                .param(json.writeValueAsString(offer)).update();
    }

    @Override
    public List<Entry> current(UUID study) {
        return jdbc.sql("""
                SELECT DISTINCT ON (evidence_id) supplier_id, offer FROM suppliers.quote_revision
                WHERE study_id = ? ORDER BY evidence_id, evidence_version DESC
                """).param(study).query((row, i) -> new Entry(row.getObject("supplier_id", UUID.class),
                        json.readValue(row.getString("offer"), Offer.class))).list();
    }

    @Override
    public List<Offer> history(UUID study, UUID supplierId) {
        // Resolve membership from the newest revision before filtering. A corrected
        // business name must not resurrect the obsolete name on a detail lookup.
        return jdbc.sql("""
                WITH current AS (
                    SELECT DISTINCT ON (evidence_id) evidence_id, supplier_id
                    FROM suppliers.quote_revision WHERE study_id = :study
                    ORDER BY evidence_id, evidence_version DESC
                )
                SELECT r.offer FROM suppliers.quote_revision r JOIN current c USING (evidence_id)
                WHERE r.study_id = :study AND c.supplier_id = :supplier
                ORDER BY evidence_id, evidence_version DESC
                """).param("study", study).param("supplier", supplierId)
                .query((row, i) -> json.readValue(row.getString("offer"), Offer.class)).list();
    }
}
