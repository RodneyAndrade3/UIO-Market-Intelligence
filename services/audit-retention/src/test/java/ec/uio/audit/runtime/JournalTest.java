package ec.uio.audit.runtime;

import ec.uio.audit.domain.Environment;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import ec.uio.contracts.audit.v1.RecordEntry;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("postgres")
class JournalTest {
    private static final PGSimpleDataSource DB = new PGSimpleDataSource();
    private static final byte[] KEY = new byte[32];
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @BeforeAll
    static void provision() throws SQLException {
        DB.setURL(System.getenv("UIO_TEST_JOURNAL_DB_URL"));
        DB.setUser(System.getenv("UIO_TEST_JOURNAL_DB_USER"));
        DB.setPassword(System.getenv("UIO_TEST_JOURNAL_DB_PASSWORD"));
        Flyway.configure().dataSource(DB).load().migrate();
        new SecureRandom().nextBytes(KEY);
        journal().provision();
    }

    private static Journal journal() {
        return new Journal(Journal.Stream.AUDIT, DB, KEY, CLOCK);
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static Fact fact() {
        return Fact.newBuilder().setActorId(id()).setEventId(id()).setCorrelationId(id())
                .setResourceKind("REPORT").setResourceId(id()).setEnvironment("LOCAL")
                .setAction("EXPORT").setResult("SUCCESS").setOccurredAt(CLOCK.instant().toString()).build();
    }

    private static Grant grant(Fact event) {
        return Grant.newBuilder().setReaderId(id()).setEventId(event.getEventId()).setResourceKind("REPORT")
                .setResourceId(event.getResourceId()).setEnvironment("LOCAL")
                .setActive(true).setVerified(true).setAuditRead(true)
                .setValidFrom(CLOCK.instant().toString()).setValidUntil(CLOCK.instant().plusSeconds(30).toString())
                .build();
    }

    private static void append(Fact event, String sender) {
        journal().execute((view, at) -> {
            view.record(RecordEntry.newBuilder().setRecordedAt(at.toString())
                    .setAuthenticatedProducer(sender).setFact(event).build());
            return null;
        });
    }

    private static Fact read(Grant grant) {
        return journal().execute((view, at) -> view.read(grant));
    }

    @Test
    void localJournalCannotBeReusedAsQaEvenWithTheSameKey() {
        var qa = new Journal(Journal.Stream.AUDIT, DB, KEY, CLOCK, Environment.QA);
        assertThrows(Journal.Unavailable.class, () -> qa.execute((view, at) -> null));
    }

    @Test
    void duplicateDeliveryAcrossInstancesDoesNotDuplicateTheRecord() throws SQLException {
        Fact event = fact();
        append(event, "MS_09");
        append(event, "MS_09");
        assertEquals(event, read(grant(event)));
        try (var connection = DB.getConnection();
             var query = connection.prepareStatement("SELECT count(*) FROM ms10_entry WHERE stream = 'AUDIT'");
             var count = query.executeQuery()) {
            count.next();
            long before = count.getLong(1);
            append(event, "MS_09");
            try (var after = query.executeQuery()) {
                after.next();
                assertEquals(before, after.getLong(1));
            }
        }
        assertThrows(IllegalStateException.class, () -> append(event, "MS_01"));
        assertThrows(IllegalStateException.class, () -> append(event.toBuilder().setResult("DENIED").build(), "MS_09"));
        assertEquals(event, read(grant(event)));
    }

    @Test
    void freshGrantsAreMandatoryAfterReplay() {
        Fact event = fact();
        append(event, "MS_09");
        Grant grant = grant(event);
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setAuditRead(false).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setActive(false).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setVerified(false).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setResourceKind("STUDY").build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setResourceId(id()).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setEnvironment("DEV").build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder().setEventId(id()).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder()
                .setValidUntil(CLOCK.instant().plusSeconds(61).toString()).build()));
        assertThrows(SecurityException.class, () -> read(grant.toBuilder()
                .setValidUntil(CLOCK.instant().toString()).build()));
        assertEquals(event, read(grant));
    }

    @Test
    void failedCommandLeavesNoEventAndUnprovisionedStreamIsUnavailable() {
        var event = fact();
        assertThrows(IllegalStateException.class, () -> journal().execute((view, at) -> {
            view.record(RecordEntry.newBuilder().setRecordedAt(at.toString())
                    .setAuthenticatedProducer("MS_09").setFact(event).build());
            throw new IllegalStateException("Rejected");
        }));
        assertThrows(SecurityException.class, () -> read(grant(event)));
        var missing = new Journal(Journal.Stream.SUPPRESSION, DB, KEY, CLOCK);
        assertThrows(Journal.Unavailable.class, () -> missing.execute((view, at) -> null));
    }
}
