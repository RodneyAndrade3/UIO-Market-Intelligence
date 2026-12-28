package ec.uio.accountsaccess;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import ec.uio.accountsaccess.adapters.in.CurrentAccountController;
import ec.uio.accountsaccess.adapters.in.StudiesController;
import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.adapters.in.security.AuthSettings;
import ec.uio.accountsaccess.adapters.in.security.SecurityConfiguration;
import ec.uio.accountsaccess.application.AccountRepository;
import ec.uio.accountsaccess.application.IdentityApprovalRepository;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthenticationTest {
    static final UUID SUBJECT = UUID.randomUUID();
    static final UUID ACCOUNT = UUID.randomUUID();
    static final String ISSUER = "https://provider.example.test/auth/v1";
    static final Map<ExternalIdentity, Account> ACCOUNTS = new HashMap<>();
    static final ProviderIdentity EMAIL = new ProviderIdentity("email", UUID.randomUUID());
    static final ProviderIdentity GOOGLE = new ProviderIdentity("google", UUID.randomUUID());
    static final ProviderIdentity MICROSOFT = new ProviderIdentity("azure", UUID.randomUUID());
    static Set<ProviderIdentity> approved;
    static String providerBody;
    static int providerStatus;
    static int directoryRequests;
    static RSAKey key;
    static ECKey ecKey;
    static HttpServer jwks;
    static String jwksUri;
    static AnnotationConfigWebApplicationContext context;
    static MockMvc mvc;

    @Configuration @EnableWebMvc @EnableWebSecurity
    static class WebConfig {
        @Bean ec.uio.accountsaccess.application.ListStudiesGateway listStudiesGateway() {
            return (actor, offset) -> new ec.uio.accountsaccess.application.ListStudiesGateway.Page(java.util.List.of(), false);
        }
        @Bean CreateStudyGateway createStudyGateway() {
            return (actor, key, input, correlation) -> new CreateStudyGateway.Result(new CreateStudyGateway.Study(
                    "synthetic-test-id", actor.id().toString(), "Draft", input.businessIdea(), input.objective(),
                    input.geographicReference(), input.geographicVersion(), "synthetic", "SYNTHETIC_UNVERIFIED", true,
                    input.proposedAudience(), "UNKNOWN", Instant.now().toString()), false);
        }
        @Bean AccountRepository accountRepository() { return identity -> Optional.ofNullable(ACCOUNTS.get(identity)); }
        @Bean IdentityApprovalRepository identityApprovalRepository() { return identity -> approved; }
    }

    @BeforeAll static void setup() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("isolated-test-key").generate();
        ecKey = new ECKeyGenerator(Curve.P_256).keyID("isolated-ec-test-key").generate();
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/user", exchange -> {
            directoryRequests++;
            assertThat(exchange.getRequestHeaders().getFirst("apikey")).isEqualTo("sb_publishable_test_only");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).startsWith("Bearer ey");
            byte[] body = providerBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(providerStatus, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        jwks.createContext("/jwks", exchange -> {
            byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        jwks.createContext("/unavailable", exchange -> { exchange.sendResponseHeaders(503, -1); exchange.close(); });
        jwks.createContext("/ecjwks", exchange -> {
            byte[] body = new JWKSet(ecKey.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        jwks.start();
        jwksUri = "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks";
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test-auth", Map.of(
                "uio.auth.issuer", ISSUER, "uio.auth.jwks-uri", jwksUri,
                "uio.auth.audience", "authenticated", "uio.auth.algorithm", "RS256",
                "uio.auth.user-uri", jwksUri.replace("/jwks", "/user"),
                "uio.auth.publishable-key", "sb_publishable_test_only")));
        context.register(WebConfig.class, SecurityConfiguration.class, CurrentAccountController.class, StudiesController.class);
        context.refresh();
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }
    @AfterAll static void close() { if (context != null) context.close(); if (jwks != null) jwks.stop(0); }
    @BeforeEach void provision() {
        ACCOUNTS.clear();
        approved = Set.of(EMAIL);
        providerStatus = 200; directoryRequests = 0;
        providerBody = userBody(SUBJECT, EMAIL);
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        ACCOUNTS.put(identity, new Account(ACCOUNT, identity, true, true, Set.of(Account.Role.STUDY_OWNER)));
    }
    static JWTClaimsSet.Builder claims() {
        var now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(ISSUER).subject(SUBJECT.toString()).audience("authenticated")
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(300)))
                .claim("role", "authenticated").claim("is_anonymous", false);
    }
    static String signed(JWTClaimsSet claims, RSAKey signingKey, JWSAlgorithm algorithm) throws Exception {
        var token = new SignedJWT(new JWSHeader.Builder(algorithm).type(JOSEObjectType.JWT).keyID(signingKey.getKeyID()).build(), claims);
        token.sign(new RSASSASigner(signingKey));
        return token.serialize();
    }
    static String valid() throws Exception { return signed(claims().build(), key, JWSAlgorithm.RS256); }

    static String userBody(UUID subject, ProviderIdentity... identities) {
        String values = Arrays.stream(identities).map(i -> "{\"provider\":\"" + i.provider()
                + "\",\"identity_id\":\"" + i.id() + "\",\"id\":\"provider-subject-not-an-identity-uuid\",\"identity_data\":{\"email\":\"same@example.test\"}}")
                .collect(java.util.stream.Collectors.joining(","));
        return "{\"id\":\"" + subject + "\",\"email\":\"same@example.test\",\"identities\":[" + values + "]}";
    }
    @Test void rejectsEmailAutoLinkedIdentityUntilExplicitApproval() throws Exception {
        String token = valid();
        providerBody = userBody(SUBJECT, EMAIL, GOOGLE);
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        approved = Set.of(EMAIL, GOOGLE);
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        // Another identity with the same email and provider does not inherit approval.
        providerBody = userBody(SUBJECT, EMAIL, new ProviderIdentity("google", UUID.randomUUID()));
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void microsoftRequiresItsOwnIdentityApprovalAndCurrentAccountStatus() throws Exception {
        providerBody = userBody(SUBJECT, MICROSOFT);
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isUnauthorized());
        approved = Set.of(MICROSOFT);
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isOk());
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        ACCOUNTS.put(identity, new Account(ACCOUNT, identity, false, true, Set.of(Account.Role.STUDY_OWNER)));
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isUnauthorized());
    }
    @Test void providerSubjectCannotSubstituteForApprovedSupabaseIdentityUuid() throws Exception {
        providerBody = userBody(SUBJECT, EMAIL).replace(EMAIL.id().toString(), UUID.randomUUID().toString())
                .replace("provider-subject-not-an-identity-uuid", EMAIL.id().toString());
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isUnauthorized());
        providerBody = "{\"id\":\"" + SUBJECT + "\",\"identities\":[{\"provider\":\"email\",\"id\":\"" + EMAIL.id() + "\"}]}";
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isUnauthorized());
    }
    @Test void identityServiceFailureMismatchOrMalformedResponseFailsClosed() throws Exception {
        String token = valid();
        for (String body : List.of(userBody(UUID.randomUUID(), EMAIL), userBody(SUBJECT), "{}", "not-json",
                userBody(SUBJECT, EMAIL, EMAIL))) {
            providerBody = body;
            mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        }
        providerBody = userBody(SUBJECT, EMAIL);
        for (int code : List.of(302, 401, 403, 503)) {
            providerStatus = code;
            mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        }
    }
    @Test void unapprovedAccountAndInvalidSignatureNeverReachIdentityDirectory() throws Exception {
        approved = Set.of();
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isUnauthorized());
        assertThat(directoryRequests).isZero();
        approved = Set.of(EMAIL);
        var other = new RSAKeyGenerator(2048).keyID(key.getKeyID()).generate();
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + signed(claims().build(), other, JWSAlgorithm.RS256)))
                .andExpect(status().isUnauthorized());
        assertThat(directoryRequests).isZero();
    }

    @Test void resolvesOnlyVerifiedIdentityAndDatabaseRoles() throws Exception {
        var token = claims().claim("user_metadata", Map.of("role", "ADMIN", "account_id", UUID.randomUUID().toString()));
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + signed(token.build(), key, JWSAlgorithm.RS256))
                        .header("X-Owner-Id", UUID.randomUUID().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(ACCOUNT.toString()))
                .andExpect(jsonPath("$.roles[0]").value("STUDY_OWNER"))
                .andExpect(header().string("Cache-Control", "no-store"));
    }
    record InvalidClaims(String label, Consumer<JWTClaimsSet.Builder> change) {
        @Override public String toString() { return label; }
    }
    static Stream<InvalidClaims> invalidClaims() {
        return Stream.of(
            new InvalidClaims("wrong issuer", b -> b.issuer("https://other.example.test")),
            new InvalidClaims("wrong audience", b -> b.audience("another-app")),
            new InvalidClaims("missing audience", b -> b.audience((String) null)),
            new InvalidClaims("expired", b -> b.issueTime(Date.from(Instant.now().minusSeconds(400))).expirationTime(Date.from(Instant.now().minusSeconds(1)))),
            new InvalidClaims("missing expiry", b -> b.expirationTime(null)),
            new InvalidClaims("missing issue time", b -> b.issueTime(null)),
            new InvalidClaims("future issue time", b -> b.issueTime(Date.from(Instant.now().plusSeconds(100)))),
            new InvalidClaims("not yet valid", b -> b.notBeforeTime(Date.from(Instant.now().plusSeconds(100)))),
            new InvalidClaims("long lifetime", b -> b.expirationTime(Date.from(Instant.now().plusSeconds(3600)))),
            new InvalidClaims("missing subject", b -> b.subject(null)),
            new InvalidClaims("malformed subject", b -> b.subject("not-a-uuid")),
            new InvalidClaims("unknown identity", b -> b.subject(UUID.randomUUID().toString())),
            new InvalidClaims("anonymous", b -> b.claim("is_anonymous", true)),
            new InvalidClaims("service role", b -> b.claim("role", "service_role")),
            new InvalidClaims("missing provider role", b -> b.claim("role", null)));
    }
    @ParameterizedTest(name = "{0}") @MethodSource("invalidClaims")
    void rejectsInvalidClaims(InvalidClaims invalid) throws Exception {
        var builder = claims(); invalid.change().accept(builder);
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + signed(builder.build(), key, JWSAlgorithm.RS256)))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""));
    }
    @Test void rejectsMissingAndUnsignedTokens() throws Exception {
        mvc.perform(get("/api/v1/account")).andExpect(status().isUnauthorized());
        String plain = new PlainJWT(claims().build()).serialize();
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + plain)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/account").param("access_token", valid())).andExpect(status().isUnauthorized());
    }
    @Test void rejectsWrongSignatureAndUnknownKey() throws Exception {
        for (String id : List.of(key.getKeyID(), "unknown-key")) {
            var other = new RSAKeyGenerator(2048).keyID(id).generate();
            mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + signed(claims().build(), other, JWSAlgorithm.RS256)))
                    .andExpect(status().isUnauthorized());
        }
    }
    @Test void rejectsDisallowedAlgorithmEvenWithTrustedKey() throws Exception {
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + signed(claims().build(), key, JWSAlgorithm.RS512)))
                .andExpect(status().isUnauthorized());
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims().build());
        token.sign(new MACSigner(new byte[32]));
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token.serialize())).andExpect(status().isUnauthorized());
    }
    @Test void disabledOrUnverifiedOrRolelessAccountsFailOnTheNextRequest() throws Exception {
        String token = valid();
        mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        for (var account : List.of(
                new Account(ACCOUNT, identity, false, true, Set.of(Account.Role.STUDY_OWNER)),
                new Account(ACCOUNT, identity, true, false, Set.of(Account.Role.STUDY_OWNER)),
                new Account(ACCOUNT, identity, true, true, Set.of()))) {
            ACCOUNTS.put(identity, account);
            mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        }
    }
    @Test void reportsAreRestrictedToAuthenticatedStudyOwners() throws Exception {
        var root = "/api/v1/studies/" + UUID.randomUUID() + "/reports";
        var id = UUID.randomUUID();
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        ACCOUNTS.put(identity, new Account(ACCOUNT, identity, true, true, Set.of(Account.Role.ADMIN)));
        for (var path : List.of(root, root + "/" + id + "/edit", root + "/" + id + "/review",
                root + "/" + id + "/export", root + "/" + id + "/download", root + "/" + id + "/revoke")) {
            mvc.perform(post(path)).andExpect(status().isUnauthorized());
            mvc.perform(post(path).header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
        }
        for (var path : List.of(root + "/last", root + "/" + id + "/versions/1")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
        }
    }
    @Test void auditLookupsNeedAuthenticationAndNeverAcceptWriteCommands() throws Exception {
        String event = "/api/v1/audit/events/" + UUID.randomUUID();
        mvc.perform(get(event)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/audit/access")).andExpect(status().isUnauthorized());
        mvc.perform(post(event).header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
    }

    @Test void analysisRoutesRequireAnAuthenticatedOwner() throws Exception {
        var path = "/api/v1/studies/" + UUID.randomUUID() + "/analysis/gaps";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/assess")).andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/decisions")).andExpect(status().isUnauthorized());
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        ACCOUNTS.put(identity, new Account(ACCOUNT, identity, true, true, Set.of(Account.Role.ADMIN)));
        mvc.perform(get(path).header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
        mvc.perform(post(path + "/assess").header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
        mvc.perform(post(path + "/decisions").header("Authorization", "Bearer " + valid())).andExpect(status().isForbidden());
    }
    @Test void studyCreationRequiresApprovedOwnerAndIgnoresSpoofedIdentityHeaders() throws Exception {
        String body = "{\"businessIdea\":\"Coffee\",\"objective\":\"Assess competition\",\"geographicReference\":\"synthetic:quito-pilot\",\"geographicVersion\":1}";
        mvc.perform(post("/api/v1/studies")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/studies").header("Authorization", "Bearer " + valid())
                .header("Idempotency-Key", "synthetic-test").header("X-Owner-Id", UUID.randomUUID().toString())
                .contentType("application/json").content(body)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.ownerAccountId").value(ACCOUNT.toString()));
        approved = Set.of();
        mvc.perform(post("/api/v1/studies").header("Authorization", "Bearer " + valid())
                .header("Idempotency-Key", "synthetic-test").contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        approved = Set.of(EMAIL);
        var identity = new ExternalIdentity(ISSUER, SUBJECT);
        ACCOUNTS.put(identity, new Account(ACCOUNT, identity, true, true, Set.of(Account.Role.ADMIN)));
        mvc.perform(post("/api/v1/studies").header("Authorization", "Bearer " + valid())
                .header("Idempotency-Key", "synthetic-test").contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/account").header("X-Owner-Id", ACCOUNT.toString())).andExpect(status().isUnauthorized());
    }
    @Test void cannotConfigureSymmetricAlgorithmsOrRemoteHttp() {
        assertThatThrownBy(() -> new AuthSettings(ISSUER, jwksUri, "authenticated", "HS256", jwksUri.replace("/jwks", "/user"), "sb_publishable_test_only")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSettings(ISSUER, "http://remote.example.test/jwks", "authenticated", "RS256", jwksUri.replace("/jwks", "/user"), "sb_publishable_test_only"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSettings(null, jwksUri, "authenticated", "RS256", jwksUri.replace("/jwks", "/user"), "sb_publishable_test_only")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSettings(ISSUER, jwksUri, "authenticated", "RS256",
                "http://remote.example.test/user", "sb_publishable_test_only")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSettings(ISSUER, jwksUri, "authenticated", "RS256",
                jwksUri.replace("/jwks", "/user"), "sb_secret_test_only")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void jwksOutageFailsClosed() {
        var decoder = new SecurityConfiguration().jwtDecoder(new AuthSettings(ISSUER,
                jwksUri.replace("/jwks", "/unavailable"), "authenticated", "RS256", jwksUri.replace("/jwks", "/user"), "sb_publishable_test_only"));
        assertThatThrownBy(() -> decoder.decode(valid())).isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
    }
    @Test void supportsExplicitEs256AndRefreshesRotatedJwks() throws Exception {
        var decoder = new SecurityConfiguration().jwtDecoder(new AuthSettings(ISSUER,
                jwksUri.replace("/jwks", "/ecjwks"), "authenticated", "ES256", jwksUri.replace("/jwks", "/user"), "sb_publishable_test_only"));
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).keyID(ecKey.getKeyID()).build(), claims().build());
        token.sign(new ECDSASigner(ecKey));
        assertThat(decoder.decode(token.serialize()).getSubject()).isEqualTo(SUBJECT.toString());
        assertThatThrownBy(() -> decoder.decode(valid())).isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
        var previous = key;
        try {
            key = new RSAKeyGenerator(2048).keyID("rotated-isolated-test-key").generate();
            mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + valid())).andExpect(status().isOk());
        } finally { key = previous; }
    }
}
