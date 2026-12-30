package ec.uio.prices.adapters.out;

import ec.uio.prices.application.PriceStore;
import ec.uio.prices.domain.Price;
import ec.uio.prices.domain.Revision;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

public final class JdbcPriceStore implements PriceStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    public JdbcPriceStore(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    @Override
    public <T> T write(UUID study, Supplier<T> action) {
        return transactions.execute(status -> {
            jdbc.update("INSERT INTO prices.study_lock VALUES (?) ON CONFLICT DO NOTHING", study);
            jdbc.queryForObject("SELECT study_id FROM prices.study_lock WHERE study_id = ? FOR UPDATE", UUID.class, study);
            return action.get();
        });
    }

    @Override
    public Optional<Receipt> replay(UUID study, UUID command, String digest) {
        return jdbc.query("SELECT study_id, request_hash, receipt FROM prices.receipt WHERE command_id = ?",
                (rs, index) -> {
                    if (!study.equals(rs.getObject(1)) || !digest.equals(rs.getString(2))) throw new Conflict();
                    return json.readValue(rs.getString(3), Receipt.class);
                }, command).stream().findFirst();
    }

    @Override
    public List<Revision> current(UUID study) {
        return jdbc.query("""
                SELECT DISTINCT ON (price_id) price_id, product_id, revision, command_id, observation
                FROM prices.revision WHERE study_id = ? ORDER BY price_id, revision DESC
                """, (rs, index) -> new Revision(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getLong(3), rs.getObject(4, UUID.class), json.readValue(rs.getString(5), Price.class)), study);
    }

    @Override
    public void append(Receipt receipt, String digest, List<Revision> revisions) {
        try {
            jdbc.update("""
                    INSERT INTO prices.receipt (command_id, study_id, request_hash, receipt)
                    VALUES (?, ?, ?, CAST(? AS jsonb))
                    """, receipt.commandId(), receipt.studyId(), digest, json.writeValueAsString(receipt));
            jdbc.batchUpdate("""
                    INSERT INTO prices.revision
                    (study_id, price_id, revision, command_id, product_id, evidence_id, evidence_version, observation)
                    VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                    """, revisions.stream().map(row -> new Object[] {receipt.studyId(), row.priceId(), row.revision(),
                    row.commandId(), row.productId(), row.price().evidenceId(), row.price().evidenceVersion(),
                    json.writeValueAsString(row.price())}).toList());
        } catch (DuplicateKeyException duplicate) {
            throw new Conflict();
        }
    }
}
