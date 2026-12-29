package ec.uio.accountsaccess;

import com.sun.net.httpserver.HttpServer;
import ec.uio.accountsaccess.adapters.in.security.AuthSettings;
import ec.uio.accountsaccess.adapters.in.security.EnrollmentSettings;
import ec.uio.accountsaccess.adapters.out.SupabaseIdentityDirectory;
import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SocialEnrollmentTest {
    private static final ExternalIdentity SUBJECT = new ExternalIdentity("https://provider.example.test", UUID.randomUUID());
    private static final UUID ID = UUID.randomUUID();
    private static final String CUTOFF = "2025-01-02T00:00:00Z";
    private static final EnrollmentSettings GOOGLE = new EnrollmentSettings(false, true, false, Instant.parse(CUTOFF));
    private static final EnrollmentSettings EMAIL = new EnrollmentSettings(true, false, false, null);
    private static final String SOURCE = """
            {"provider":"google","identity_id":"%s","user_id":"%s",
             "identity_data":{"email":"owner@example.test","email_verified":true}}
            """.formatted(ID, SUBJECT.subject());
    private static final String USER = """
            {"id":"%s","email":"owner@example.test","is_anonymous":false,
             "created_at":"%s","email_confirmed_at":"2025-01-02T00:00:01Z",
             "user_metadata":{"email_verified":true,"provider":"google"},
             "identities":[%s]}
            """.formatted(SUBJECT.subject(), CUTOFF, SOURCE);
    private static HttpServer provider;
    private static SupabaseIdentityDirectory directory;
    private static volatile String body;

    @BeforeAll static void start() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/user", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        provider.start();
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        directory = new SupabaseIdentityDirectory(new AuthSettings(SUBJECT.issuer(), base + "/jwks",
                "authenticated", "RS256", base + "/user", "sb_publishable_test_only"));
    }

    @AfterAll static void stop() { provider.stop(0); }

    private static ProviderIdentity verify(String response, EnrollmentSettings settings) {
        body = response;
        return directory.confirmedIdentity(SUBJECT, "test-only", settings);
    }

    private static void deny(String response, EnrollmentSettings settings) {
        assertThatThrownBy(() -> verify(response, settings)).isInstanceOf(ResolveAccount.AccountUnavailable.class);
    }

    @Test void acceptsAtCutoffAndKeepsFlagsIndependent() {
        var env = new MockEnvironment();
        deny(USER, EnrollmentSettings.from(env));
        env.setProperty("uio.auth.google-enrollment", "true");
        deny(USER, EnrollmentSettings.from(env));
        env.setProperty("uio.auth.enrollment-since", "invalidZ");
        deny(USER, EnrollmentSettings.from(env));
        env.setProperty("uio.auth.enrollment-since", CUTOFF);
        assertThat(verify(USER, EnrollmentSettings.from(env))).isEqualTo(new ProviderIdentity("google", ID));
        deny(USER, new EnrollmentSettings(true, false, false, Instant.parse(CUTOFF)));
        String emailUser = USER.replace(SOURCE, SOURCE.replace("google", "email"));
        deny(emailUser, GOOGLE);
        assertThat(verify(emailUser, EMAIL)).isEqualTo(new ProviderIdentity("email", ID));
    }

    @Test void microsoftRequiresIndependentOptInAndVerifiedAzureIdentity() {
        var env = new MockEnvironment();
        env.setProperty("uio.auth.microsoft-enrollment", "true");
        String microsoft = USER.replace(SOURCE, SOURCE.replace("google", "azure"));
        deny(microsoft, EnrollmentSettings.from(env));
        env.setProperty("uio.auth.enrollment-since", CUTOFF);
        var policy = EnrollmentSettings.from(env);
        assertThat(verify(microsoft, policy)).isEqualTo(new ProviderIdentity("azure", ID));
        deny(USER, policy);
        deny(microsoft, GOOGLE);
        deny(microsoft.replace(CUTOFF, "2024-03-01T01:00:00Z"), policy);
        deny(microsoft.replace("azure", "microsoft"), policy);
        deny(microsoft.replace("owner@example.test", "pilot@uce.edu.ec")
                .replace("email_verified", "unverified"), policy);
        deny(microsoft.replace("true", "false"), policy);
        deny(microsoft.replace("true", "\"true\""), policy);
        deny(USER.replace(SOURCE, SOURCE + "," + SOURCE.replace("google", "azure")), policy);
    }

    @Test void rejectsOlderUnconfirmedAnonymousOrLinkedIdentities() {
        for (String response : List.of(
                USER.replace(CUTOFF, "2025-01-01T23:59:59.999Z"),
                USER.replace(CUTOFF, "2999-01-01T00:00:00Z"),
                USER.replace("created_at", "updated_at"),
                USER.replace(CUTOFF, "invalid-date"),
                USER.replace("email_confirmed_at", "updated_at"),
                USER.replace("false", "true"),
                USER.replace(SOURCE, SOURCE + "," + SOURCE.replace("google", "email")))) {
            deny(response, GOOGLE);
        }
    }

    @Test void rejectsUntrustedProviderDataEvenWhenUserMetadataClaimsVerification() {
        for (String source : List.of(
                SOURCE.replace("google", "azure"),
                SOURCE.replace("identity_id", "id"),
                SOURCE.replace(SUBJECT.subject().toString(), UUID.randomUUID().toString()),
                SOURCE.replace("owner@", "another@"),
                SOURCE.replace("identity_data", "user_metadata"),
                SOURCE.replace("email_verified", "unverified"),
                SOURCE.replace("true", "false"),
                SOURCE.replace("true", "\"true\""),
                SOURCE.replace("true", "1"))) {
            deny(USER.replace(SOURCE, source), GOOGLE);
        }
    }
}
