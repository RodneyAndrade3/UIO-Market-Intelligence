package ec.uio.audit.runtime;

import ec.uio.audit.domain.Environment;
import ec.uio.contracts.audit.v1.Fact;
import ec.uio.contracts.audit.v1.Grant;
import ec.uio.contracts.audit.v1.RecordEntry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaSettingsTest {
    private static final Map<String, String> ENV = Map.of(
            "UIO_ENVIRONMENT", "qa", "UIO_AUDIT_QA_ENABLED", "true",
            "UIO_DB_HOST", "uio-qa-audit-retention.fixture.us-east-1.rds.amazonaws.com",
            "UIO_JOURNAL_DB_HOST", "uio-qa-suppression.fixture.us-east-1.rds.amazonaws.com");
    private static final String BUNDLE = """
            {"spring":{"application":{"name":"audit-retention"},
             "datasource":{"url":"jdbc:postgresql://${UIO_DB_HOST}/audit_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt",
                           "username":"uio_audit_app","password":"%s"}},
             "journal":{"url":"jdbc:postgresql://${UIO_JOURNAL_DB_HOST}/suppression_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt",
                        "username":"uio_suppression_app","password":"%s"},"auditKey":"%s"}
            """.formatted("x".repeat(32), "y".repeat(32), Base64.getEncoder().encodeToString(new byte[32]));

    @Test void localByDefaultAndQaRequiresBothSwitches() {
        assertFalse(QaSettings.enabled(Map.of()));
        assertTrue(QaSettings.enabled(ENV));
        assertThrows(IllegalArgumentException.class, () -> QaSettings.enabled(Map.of("UIO_ENVIRONMENT", "qa")));
        assertThrows(IllegalArgumentException.class, () -> QaSettings.enabled(Map.of("UIO_AUDIT_QA_ENABLED", "true")));
        assertThrows(IllegalArgumentException.class, () -> QaSettings.enabled(Map.of("UIO_ENVIRONMENT", "prod")));
    }

    @Test void privateDatabasesRequireExactSeparateTlsEndpoints() {
        var settings = parse(BUNDLE);
        assertEquals("audit_db", settings.audit.getDatabaseName());
        assertEquals("suppression_db", settings.suppression.getDatabaseName());
        assertEquals(ENV.get("UIO_DB_HOST"), settings.audit.getServerNames()[0]);
        assertEquals(ENV.get("UIO_JOURNAL_DB_HOST"), settings.suppression.getServerNames()[0]);
        assertEquals("verify-full", settings.audit.getSslMode());
        assertEquals("/run/uio-tls/rds-ca.crt", settings.suppression.getSslRootCert());
        var mixed = new java.util.HashMap<>(ENV);
        mixed.put("UIO_JOURNAL_DB_HOST", ENV.get("UIO_DB_HOST"));
        assertThrows(IllegalArgumentException.class, () -> QaSettings.parse(mixed, BUNDLE.getBytes(StandardCharsets.UTF_8)));
        for (String bad : List.of(BUNDLE.replace("verify-full", "disable"), BUNDLE.replace("audit_db", "postgres"),
                BUNDLE.replace("UIO_DB_HOST", "UIO_JOURNAL_DB_HOST"), BUNDLE.replace("audit_app", "admin"),
                BUNDLE.replace("y".repeat(32), "x".repeat(32)), BUNDLE.replace("auditKey", "unknown"),
                BUNDLE.replace("AAAA", "AB"), BUNDLE + "{}",
                BUNDLE.replace("\"spring\":", "\"spring\":{},\"spring\":"))) {
            var error = assertThrows(IllegalArgumentException.class, () -> parse(bad));
            assertEquals("Invalid QA audit settings", error.getMessage());
        }
    }

    private static QaSettings parse(String value) {
        return QaSettings.parse(ENV, value.getBytes(StandardCharsets.UTF_8));
    }

    @Test void qaTransportExcludesRetentionAndUnapprovedCallers() {
        var qa = new Workload(true);
        assertTrue(qa.permits("MS_01", "Read"));
        assertTrue(qa.permits("MS_01", "Append"));
        assertFalse(qa.permits("MS_02", "Read"));
        assertFalse(qa.permits("MS_09", "Append"));
        for (String rpc : List.of("Plan", "Acknowledge", "ConfirmExpiry", "Status", "Unknown")) {
            assertFalse(qa.permits("MS_01", rpc));
            assertFalse(qa.permits("MS_02", rpc));
        }
    }

    @Test void qaProjectionRefusesForeignFactsAndGrants() {
        var qa = new Projection(UUID.randomUUID(), Journal.Stream.AUDIT, Environment.QA);
        var now = Instant.now();
        qa.advance(now);
        var fact = Fact.newBuilder().setActorId(id()).setEventId(id()).setCorrelationId(id())
                .setResourceKind("STUDY").setResourceId(id()).setEnvironment("QA")
                .setAction("READ").setResult("SUCCESS").setOccurredAt(now.toString()).build();
        var event = RecordEntry.newBuilder().setRecordedAt(now.toString()).setAuthenticatedProducer("MS_01")
                .setFact(fact).build();
        assertThrows(IllegalArgumentException.class, () -> qa.record(event.toBuilder()
                .setFact(fact.toBuilder().setEnvironment("LOCAL")).build()));
        qa.record(event);
        var grant = Grant.newBuilder().setReaderId(id()).setEventId(fact.getEventId())
                .setResourceKind("STUDY").setResourceId(fact.getResourceId()).setEnvironment("QA")
                .setActive(true).setVerified(true).setAuditRead(true)
                .setValidFrom(now.toString()).setValidUntil(now.plusSeconds(30).toString()).build();
        assertEquals(fact, qa.read(grant));
        assertThrows(SecurityException.class, () -> qa.read(grant.toBuilder().setEnvironment("LOCAL").build()));
        assertThrows(SecurityException.class, () -> qa.read(grant.toBuilder().setResourceId(id()).build()));
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
