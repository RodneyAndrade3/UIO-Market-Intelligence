package ec.uio.accountsaccess;

import ec.uio.accountsaccess.adapters.out.JdbcAccountRepository;
import ec.uio.accountsaccess.adapters.out.JdbcIdentityApprovalRepository;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("postgres")
class AccountMigrationTest {
    @Test void upgradesExistingV1AndPreservesAccountsOnReplay() throws Exception {
        var source = new DriverManagerDataSource(required("TEST_DB_URL"), required("TEST_DB_USER"), required("TEST_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        String database = jdbc.queryForObject("SELECT current_database()", String.class);
        assertThat(database).startsWith("uio_accounts_test_");
        var v1 = Flyway.configure().dataSource(source).target("1").load();
        assertThat(v1.migrate().migrationsExecuted).isEqualTo(1);
        jdbc.execute("CREATE TABLE accounts.migration_sentinel (value TEXT PRIMARY KEY)");
        jdbc.update("INSERT INTO accounts.migration_sentinel VALUES ('synthetic-v1-data')");
        var flyway = Flyway.configure().dataSource(source).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(3);
        flyway.validate();
        UUID accountId = UUID.randomUUID();
        UUID subject = UUID.randomUUID();
        var identity = new ExternalIdentity("https://provider.example.test/auth/v1", subject);
        jdbc.update("INSERT INTO accounts.account(id) VALUES (?)", accountId);
        jdbc.update("INSERT INTO accounts.external_identity(issuer,subject,account_id) VALUES (?,?,?)", identity.issuer(), subject, accountId);
        var repository = new JdbcAccountRepository(jdbc);
        var approvals = new JdbcIdentityApprovalRepository(jdbc);
        assertThat(approvals.approved(identity)).isEmpty();
        UUID providerIdentity = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts.approved_provider_identity VALUES (?,?,?,?)",
                identity.issuer(), subject, "email", providerIdentity);
        assertThat(approvals.approved(identity)).containsExactly(new ProviderIdentity("email", providerIdentity));
        assertThat(approvals.approved(new ExternalIdentity(identity.issuer(), UUID.randomUUID()))).isEmpty();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO accounts.approved_provider_identity VALUES (?,?,?,?)",
                identity.issuer(), UUID.randomUUID(), "google", UUID.randomUUID()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO accounts.approved_provider_identity VALUES (?,?,?,?)",
                identity.issuer(), subject, "unapproved-provider", UUID.randomUUID()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        var initial = repository.findByIdentity(identity).orElseThrow();
        assertThat(initial.canSignIn()).isFalse();
        assertThat(initial.active()).isFalse();
        assertThat(initial.emailVerified()).isFalse();
        assertThat(initial.roles()).isEmpty();
        jdbc.update("UPDATE accounts.account SET active = TRUE WHERE id = ?", accountId);
        jdbc.update("UPDATE accounts.external_identity SET email_verified = TRUE WHERE account_id = ?", accountId);
        jdbc.update("INSERT INTO accounts.account_role VALUES (?, 'STUDY_OWNER')", accountId);
        jdbc.update("INSERT INTO accounts.account_role VALUES (?, 'ADMIN')", accountId);
        assertThat(repository.findByIdentity(identity).orElseThrow().canSignIn()).isTrue();
        assertThat(repository.findByIdentity(identity).orElseThrow().roles()).containsExactlyInAnyOrder(Account.Role.STUDY_OWNER, Account.Role.ADMIN);
        assertThat(repository.findByIdentity(new ExternalIdentity("https://other.example.test", subject))).isEmpty();
        assertThat(repository.findByIdentity(new ExternalIdentity(identity.issuer(), UUID.randomUUID()))).isEmpty();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO accounts.external_identity(issuer,subject,account_id) VALUES (?,?,?)", identity.issuer(), subject, accountId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO accounts.account_role VALUES (?, 'SUPERUSER')", accountId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO accounts.account_role VALUES (?, 'STUDY_OWNER')", UUID.randomUUID()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();
        assertThat(jdbc.queryForObject("SELECT value FROM accounts.migration_sentinel", String.class)).isEqualTo("synthetic-v1-data");
        assertThat(repository.findByIdentity(identity).orElseThrow().id()).isEqualTo(accountId);
        jdbc.update("UPDATE accounts.account SET active = FALSE WHERE id = ?", accountId);
        assertThat(repository.findByIdentity(identity).orElseThrow().canSignIn()).isFalse();
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'accounts'", String.class))
                .noneMatch(column -> column.contains("password"));
        verifyRunningApplication(jdbc, accountId, identity, providerIdentity);
    }

    private void verifyRunningApplication(JdbcTemplate jdbc, UUID accountId, ExternalIdentity identity, UUID providerIdentity) throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("postgres-runtime-test-only").generate();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user", exchange -> {
            byte[] bytes = ("{\"id\":\"" + identity.subject() + "\",\"identities\":[{\"provider\":\"email\",\"id\":\"provider-subject\",\"identity_id\":\""
                    + providerIdentity + "\"}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.createContext("/jwks", exchange -> {
            byte[] bytes = new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        Map<String, Object> isolated = new HashMap<>(Map.of(
                "spring.datasource.url", required("TEST_DB_URL"), "spring.datasource.username", required("TEST_DB_USER"),
                "spring.datasource.password", required("TEST_DB_PASSWORD"), "uio.auth.issuer", identity.issuer(),
                "uio.auth.jwks-uri", "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks",
                "uio.auth.algorithm", "RS256", "uio.auth.audience", "authenticated", "server.port", "0",
                "spring.main.banner-mode", "off"));
        isolated.put("uio.auth.user-uri", "http://127.0.0.1:" + server.getAddress().getPort() + "/user");
        isolated.put("uio.auth.publishable-key", "sb_publishable_test_only");
        try (var app = new SpringApplicationBuilder(AccountsAccessApplication.class).initializers(application ->
                application.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("isolated-runtime-test", isolated))).run()) {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var client = HttpClient.newHttpClient();
            var base = "http://127.0.0.1:" + port;
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base + "/actuator/health")).build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            var accountUri = URI.create(base + "/api/v1/account");
            assertThat(client.send(HttpRequest.newBuilder(accountUri).build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(),
                    new JWTClaimsSet.Builder().issuer(identity.issuer()).subject(identity.subject().toString()).audience("authenticated")
                            .claim("role", "authenticated").issueTime(Date.from(Instant.now().minusSeconds(1)))
                            .expirationTime(Date.from(Instant.now().plusSeconds(300))).build());
            token.sign(new RSASSASigner(key));
            var request = HttpRequest.newBuilder(accountUri).header("Authorization", "Bearer " + token.serialize()).build();
            jdbc.update("UPDATE accounts.account SET active = TRUE WHERE id = ?", accountId);
            var accepted = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.body()).contains(accountId.toString());
            jdbc.update("UPDATE accounts.account SET active = FALSE WHERE id = ?", accountId);
            assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        } finally { server.stop(0); }
    }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " must reference an isolated test database");
        return value;
    }
}
