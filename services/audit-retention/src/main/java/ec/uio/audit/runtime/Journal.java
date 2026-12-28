package ec.uio.audit.runtime;

import ec.uio.audit.domain.Environment;
import ec.uio.contracts.audit.v1.RecordEntry;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;

/** One serializable command at a time per stream. Verify every entry before delegating. */
final class Journal {
    enum Stream { AUDIT, SUPPRESSION }
    private final Environment environment;
    private final Stream stream;
    private final DataSource database;
    private final SecretKeySpec secret;
    private final Clock clock;

    Journal(Stream stream, DataSource database, byte[] key, Clock clock) {
        this(stream, database, key, clock, Environment.LOCAL);
    }

    Journal(Stream stream, DataSource database, byte[] key, Clock clock, Environment environment) {
        if (environment != Environment.QA && environment != Environment.LOCAL) throw new IllegalArgumentException();
        this.environment = environment;
        if (key.length != 32) throw new IllegalArgumentException("Expected a 32-byte integrity key");
        this.stream = stream;
        this.database = database;
        this.clock = clock;
        secret = new SecretKeySpec(key, "HmacSHA256");
    }

    // Provision explicitly. A missing head at runtime must never initialize an empty journal.
    void provision() throws SQLException {
        UUID id = UUID.randomUUID();
        try (var c = database.getConnection();
             var statement = c.prepareStatement("INSERT INTO ms10_head VALUES (?, ?, 0, ?) ON CONFLICT DO NOTHING")) {
            statement.setString(1, stream.name());
            statement.setObject(2, id);
            statement.setBytes(3, tag(id, 0, new byte[0], new byte[0]));
            statement.executeUpdate();
        }
    }

    private byte[] tag(UUID id, long revision, byte[] prior, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(secret.getAlgorithm());
            mac.init(secret);
            mac.update(("MS10/" + environment + "/v1/" + stream + "/" + id).getBytes(StandardCharsets.US_ASCII));
            mac.update(ByteBuffer.allocate(Long.BYTES).putLong(revision).array());
            mac.update(prior);
            return mac.doFinal(payload);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Integrity unavailable", failure);
        }
    }

    static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;
        Unavailable() { super("Journal unavailable"); }
    }

    <T> T execute(BiFunction<Projection, Instant, T> action) {
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            try {
                var result = locked(c, action);
                c.commit();
                return result;
            } catch (RuntimeException | SQLException failed) {
                c.rollback();
                throw failed;
            }
        } catch (SQLException failure) {
            throw new Unavailable();
        }
    }

    private <T> T locked(Connection c, BiFunction<Projection, Instant, T> action) throws SQLException {
        try (var timeout = c.createStatement()) {
            timeout.execute("SET LOCAL lock_timeout = '3s'");
        }
        try (var head = c.prepareStatement("SELECT * FROM ms10_head WHERE stream = ? FOR UPDATE")) {
            head.setString(1, stream.name());
            try (var current = head.executeQuery()) {
                if (!current.next()) throw new Unavailable();
                UUID id = current.getObject("journal_id", UUID.class);
                var projection = new Projection(id, stream, environment);
                long revision = 0;
                byte[] prior = tag(id, 0, new byte[0], new byte[0]);
                try (var query = c.prepareStatement("SELECT * FROM ms10_entry WHERE stream = ? ORDER BY revision")) {
                    query.setString(1, stream.name());
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) {
                            byte[] payload = rows.getBytes("payload");
                            prior = tag(id, ++revision, prior, payload);
                            if (rows.getLong("revision") != revision ||
                                    !MessageDigest.isEqual(prior, rows.getBytes("tag"))) throw new Unavailable();
                            projection.replay(RecordEntry.parseFrom(payload));
                        }
                    }
                } catch (java.io.IOException | RuntimeException invalid) {
                    throw new Unavailable();
                }
                if (revision != current.getLong("revision") ||
                        !MessageDigest.isEqual(prior, current.getBytes("tag"))) throw new Unavailable();
                Instant now = clock.instant();
                projection.advance(now);
                T result = action.apply(projection, now);
                if (projection.pending != null) {
                    byte[] data = projection.pending.toByteArray();
                    append(c, revision + 1, data, tag(id, revision + 1, prior, data));
                }
                return result;
            }
        }
    }

    private void append(Connection c, long revision, byte[] data, byte[] tag) throws SQLException {
        try (var insert = c.prepareStatement("INSERT INTO ms10_entry VALUES (?, ?, ?, ?)");
             var update = c.prepareStatement("UPDATE ms10_head SET revision = ?, tag = ? WHERE stream = ?")) {
            insert.setString(1, stream.name());
            insert.setLong(2, revision);
            insert.setBytes(3, data);
            insert.setBytes(4, tag);
            insert.executeUpdate();
            update.setLong(1, revision);
            update.setBytes(2, tag);
            update.setString(3, stream.name());
            if (update.executeUpdate() != 1) throw new Unavailable();
        }
    }
}
