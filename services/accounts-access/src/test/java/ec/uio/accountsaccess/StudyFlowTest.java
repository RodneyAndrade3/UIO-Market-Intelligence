package ec.uio.accountsaccess;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import ec.uio.contracts.studies.v1.Actor;
import ec.uio.contracts.studies.v1.CreateStudyRequest;
import ec.uio.contracts.studies.v1.ResolveStudyScopeRequest;
import ec.uio.contracts.studies.v1.StudiesGrpc;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyAuthorizationGrpc;
import ec.uio.contracts.studies.v1.StudyInput;
import ec.uio.contracts.studies.v1.StudyOperation;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("study-flow")
class StudyFlowTest {
    private static final String BODY = """
            {"businessIdea":"Synthetic coffee shop","objective":"Assess nearby competition",
             "geographicReference":"synthetic:quito-pilot","geographicVersion":1,"proposedAudience":"Proposed commuters"}
            """;
    private final JsonMapper json = new JsonMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @Test void verifiedRestIdentityCreatesDurableDraftThroughAuthenticatedGrpc() throws Exception {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(required("TEST_DB_URL"), required("TEST_DB_USER"), required("TEST_DB_PASSWORD")));
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).startsWith("uio_accounts_test_");
        UUID owner = UUID.randomUUID(), subject = UUID.randomUUID(), provider = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID(), otherSubject = UUID.randomUUID();
        UUID otherProvider = UUID.randomUUID();
        String issuer = "https://synthetic-provider.example.test/auth/v1";
        for (var pair : List.of(Map.entry(owner, subject), Map.entry(otherOwner, otherSubject))) {
            jdbc.update("INSERT INTO accounts.account(id,active) VALUES (?,true)", pair.getKey());
            jdbc.update("INSERT INTO accounts.external_identity(issuer,subject,account_id,email_verified) VALUES (?,?,?,true)", issuer, pair.getValue(), pair.getKey());
            jdbc.update("INSERT INTO accounts.account_role VALUES (?,'STUDY_OWNER')", pair.getKey());
            jdbc.update("INSERT INTO accounts.approved_provider_identity VALUES (?,?,?,?)", issuer, pair.getValue(), "email",
                    pair.getKey().equals(owner) ? provider : otherProvider);
        }
        var key = new RSAKeyGenerator(2048).keyID("synthetic-flow-key").generate();
        String token = token(issuer, subject, key), otherToken = token(issuer, otherSubject, key);
        var providerServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerServer.createContext("/jwks", exchange -> {
            byte[] bytes = new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        providerServer.createContext("/user", exchange -> {
            String actorSubject = exchange.getRequestHeaders().getFirst("Authorization").equals("Bearer " + otherToken)
                    ? otherSubject.toString() : subject.toString();
            UUID identityId = actorSubject.equals(subject.toString()) ? provider : otherProvider;
            byte[] bytes = ("{\"id\":\"" + actorSubject + "\",\"identities\":[{\"provider\":\"email\",\"identity_id\":\"" + identityId + "\"}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        providerServer.start();
        String providerBase = "http://127.0.0.1:" + providerServer.getAddress().getPort();
        var settings = new HashMap<String, Object>();
        settings.put("spring.datasource.url", required("TEST_DB_URL"));
        settings.put("spring.datasource.username", required("TEST_DB_USER"));
        settings.put("spring.datasource.password", required("TEST_DB_PASSWORD"));
        settings.putAll(Map.of("uio.auth.issuer", issuer, "uio.auth.jwks-uri", providerBase + "/jwks",
                "uio.auth.user-uri", providerBase + "/user", "uio.auth.publishable-key", "sb_publishable_synthetic_only",
                "uio.auth.algorithm", "RS256", "uio.auth.audience", "authenticated", "server.port", "0",
                "uio.studies.host", "localhost", "uio.studies.port", required("TEST_STUDIES_PORT")));
        try (var app = new SpringApplicationBuilder(AccountsAccessApplication.class).initializers(context ->
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("study-flow", settings))).run()) {
            String url = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort() + "/api/v1/studies";
            var specification = client.send(HttpRequest.newBuilder(URI.create(url.replace("/api/v1/studies", "/openapi.yaml")))
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(specification.statusCode()).isEqualTo(200);
            assertThat(specification.body()).contains("openapi: 3.1.0", "/api/v1/studies:");
            assertThat(post(url, "", "key", BODY).statusCode()).isEqualTo(401);
            var first = post(url, token, "rest-key", BODY);
            assertThat(first.statusCode()).isEqualTo(201);
            var study = json.readTree(first.body());
            assertThat(study.path("ownerAccountId").stringValue()).isEqualTo(owner.toString());
            assertThat(study.path("state").stringValue()).isEqualTo("Draft");
            assertThat(study.path("geographicStatus").stringValue()).isEqualTo("SYNTHETIC_UNVERIFIED");
            assertThat(study.path("synthetic").asBoolean()).isTrue();
            assertThat(study.path("audienceStatus").stringValue()).isEqualTo("PROPOSED");
            java.nio.file.Files.writeString(Path.of(required("TEST_TLS_DIR")).getParent().resolve("created-study.json"), first.body());
            verifyServiceScopes(study.path("id").stringValue(), owner, issuer, subject);
            var replay = post(url, token, "rest-key", BODY);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(json.readTree(replay.body())).isEqualTo(study);
            assertThat(replay.headers().firstValue("Idempotency-Replayed")).contains("true");
            assertThat(post(url, token, "rest-key", BODY.replace("coffee", "bakery")).statusCode()).isEqualTo(409);
            var foreign = post(url, otherToken, "rest-key", BODY);
            assertThat(foreign.statusCode()).isEqualTo(201);
            assertThat(json.readTree(foreign.body()).path("id")).isNotEqualTo(study.path("id"));
            assertThat(json.readTree(foreign.body()).path("ownerAccountId").stringValue()).isEqualTo(otherOwner.toString());
            for (String invalid : List.of("{}", "[]", BODY.replace("\"geographicVersion\":1", "\"geographicVersion\":0"),
                    BODY.replace("Synthetic coffee shop", " "), BODY.replace("1,\"proposedAudience\"", "1.5,\"proposedAudience\""),
                    BODY.replace("\"businessIdea\"", "\"ownerAccountId\":\"" + otherOwner + "\",\"businessIdea\""),
                    BODY.replace("\"proposedAudience\"", "\"audienceStatus\":\"VALIDATED\",\"proposedAudience\""))) {
                assertThat(post(url, token, "invalid", invalid).statusCode()).isEqualTo(400);
            }
            assertThat(post(url, token, "", BODY).statusCode()).isEqualTo(400);
            var unknown = post(url, token, "unknown", BODY.replace("synthetic:quito-pilot", "real:unverified"));
            assertThat(unknown.statusCode()).isEqualTo(400);
            assertThat(unknown.body()).contains("UNKNOWN_GEOGRAPHIC_REFERENCE");
            assertThat(post(url, token, "version", BODY.replace("\"geographicVersion\":1", "\"geographicVersion\":2")).body())
                    .contains("UNSUPPORTED_GEOGRAPHIC_VERSION");
            var futures = IntStream.range(0, 8).mapToObj(i -> client.sendAsync(request(url, token, "rest-race", BODY), HttpResponse.BodyHandlers.ofString())).toList();
            var concurrent = new java.util.ArrayList<HttpResponse<String>>();
            for (var future : futures) concurrent.add(future.get(20, TimeUnit.SECONDS));
            assertThat(concurrent.stream().filter(r -> r.statusCode() == 201).count()).isEqualTo(1);
            assertThat(concurrent.stream().filter(r -> r.statusCode() == 200).count()).isEqualTo(7);
            assertThat(concurrent.stream().map(r -> json.readTree(r.body()).path("id").stringValue()).distinct().count()).isEqualTo(1);
            // Disabled accounts and withdrawn identity approval are checked on every create, including replays.
            jdbc.update("UPDATE accounts.account SET active=false WHERE id=?", owner);
            assertThat(post(url, token, "rest-key", BODY).statusCode()).isEqualTo(401);
            jdbc.update("UPDATE accounts.account SET active=true WHERE id=?", owner);
            jdbc.update("DELETE FROM accounts.approved_provider_identity WHERE subject=?", subject);
            assertThat(post(url, token, "rest-key", BODY).statusCode()).isEqualTo(401);
            jdbc.update("DELETE FROM accounts.account_role WHERE account_id=?", otherOwner);
            jdbc.update("INSERT INTO accounts.account_role VALUES (?,'ADMIN')", otherOwner);
            assertThat(post(url, otherToken, "admin", BODY).statusCode()).isEqualTo(403);
        } finally { providerServer.stop(0); }
        verifyGrpcBoundary(owner, issuer, subject);
    }
    private void verifyGrpcBoundary(UUID owner, String issuer, UUID subject) throws Exception {
        var request = CreateStudyRequest.newBuilder().setIdempotencyKey("grpc-boundary")
                .setActor(Actor.newBuilder().setAccountId(owner.toString()).setIssuer(issuer).setSubject(subject.toString())
                        .setActive(true).setVerified(true).addRoles("STUDY_OWNER").setCorrelationId(UUID.randomUUID().toString()))
                .setInput(StudyInput.newBuilder().setBusinessIdea("Synthetic").setObjective("Test")
                        .setGeographicReference("synthetic:quito-pilot").setGeographicVersion(1)).build();
        for (String identity : List.of("accounts", "other", "untrusted", "none", "plaintext", "wrong-server")) {
            var channel = channel(identity);
            try {
                var stub = StudiesGrpc.newBlockingStub(channel).withDeadlineAfter(4, TimeUnit.SECONDS);
                if (identity.equals("accounts")) {
                    var result = stub.createStudy(request);
                    assertThat(result.getStudy().getAudienceStatus()).isEqualTo("UNKNOWN");
                    assertThatThrownBy(() -> stub.createStudy(request.toBuilder().setActor(request.getActor().toBuilder().clearRoles()).build()))
                            .isInstanceOfSatisfying(StatusRuntimeException.class, error -> assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
                    assertThatThrownBy(() -> stub.createStudy(request.toBuilder().setActor(request.getActor().toBuilder().setSubject("invalid")).build()))
                            .isInstanceOfSatisfying(StatusRuntimeException.class, error -> assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
                } else {
                    assertThatThrownBy(() -> stub.createStudy(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
                            error -> assertThat(error.getStatus().getCode()).isIn(Status.Code.UNAUTHENTICATED, Status.Code.UNAVAILABLE));
                }
            } finally { channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS); }
        }
    }
    private void verifyServiceScopes(String studyId, UUID owner, String issuer, UUID subject) throws Exception {
        var actor = Actor.newBuilder().setAccountId(owner.toString()).setIssuer(issuer).setSubject(subject.toString())
                .setActive(true).setVerified(true).addRoles("STUDY_OWNER").build();
        var access = StudyAccess.newBuilder().setStudyId(studyId).setActor(actor).build();
        verifyScope(access, owner, "suppliers", StudyOperation.SUPPLIER_READ, StudyOperation.SUPPLIER_WRITE);
        verifyScope(access, owner, "surveys", StudyOperation.SURVEY_READ, StudyOperation.SURVEY_WRITE);
        verifyScope(access, owner, "analysis", StudyOperation.ANALYSIS_READ, StudyOperation.ANALYSIS_WRITE);
        verifyScope(access, owner, "reports", StudyOperation.REPORT_READ, StudyOperation.REPORT_WRITE);
    }

    private void verifyScope(StudyAccess access, UUID owner, String service, StudyOperation readOperation,
                             StudyOperation writeOperation) throws Exception {
        var actor = access.getActor();
        var read = ResolveStudyScopeRequest.newBuilder().setAccess(access).setOperation(readOperation).build();
        var write = read.toBuilder().setOperation(writeOperation).build();
        for (String identity : List.of(service, "prices")) {
            var clientChannel = channel(identity);
            try {
                var stub = StudyAuthorizationGrpc.newBlockingStub(clientChannel).withDeadlineAfter(10, TimeUnit.SECONDS);
                if (identity.equals("prices")) {
                    rejectScope(stub, read, Status.Code.PERMISSION_DENIED);
                    rejectScope(stub, write, Status.Code.PERMISSION_DENIED);
                    continue;
                }
                var scope = stub.resolveStudyScope(read);
                assertThat(scope.getOwnerAccountId()).isEqualTo(owner.toString());
                var current = access.toBuilder().setExpected(scope.getRevision()).build();
                assertThat(stub.resolveStudyScope(write.toBuilder().setAccess(current).build())).isEqualTo(scope);
                rejectScope(stub, write, Status.Code.INVALID_ARGUMENT);
                var stale = current.toBuilder().setExpected(scope.getRevision().toBuilder()
                        .setControlEpoch(scope.getRevision().getControlEpoch() + 1));
                rejectScope(stub, write.toBuilder().setAccess(stale).build(), Status.Code.FAILED_PRECONDITION);
                var foreign = access.toBuilder().setActor(actor.toBuilder().setAccountId(UUID.randomUUID().toString()));
                rejectScope(stub, read.toBuilder().setAccess(foreign).build(), Status.Code.NOT_FOUND);
                var inactive = access.toBuilder().setActor(actor.toBuilder().setActive(false));
                rejectScope(stub, read.toBuilder().setAccess(inactive).build(), Status.Code.PERMISSION_DENIED);
                for (var op : StudyOperation.values()) {
                    if (op == StudyOperation.UNRECOGNIZED || op == StudyOperation.STUDY_OPERATION_UNSPECIFIED
                            || op == readOperation || op == writeOperation) continue;
                    rejectScope(stub, read.toBuilder().setOperation(op).build(), Status.Code.PERMISSION_DENIED);
                }
            } finally {
                clientChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void rejectScope(StudyAuthorizationGrpc.StudyAuthorizationBlockingStub stub,
                                    ResolveStudyScopeRequest request, Status.Code expected) {
        assertThatThrownBy(() -> stub.resolveStudyScope(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
                error -> assertThat(error.getStatus().getCode()).isEqualTo(expected));
    }

    private ManagedChannel channel(String identity) throws Exception {
        var builder = NettyChannelBuilder.forAddress("localhost", Integer.parseInt(required("TEST_STUDIES_PORT")));
        if (identity.equals("plaintext")) return builder.usePlaintext().build();
        Path tls = Path.of(required("TEST_TLS_DIR"));
        var ssl = GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile());
        if (!identity.equals("none")) {
            String name = identity.equals("wrong-server") ? "accounts" : identity;
            ssl.keyManager(tls.resolve(name + ".crt").toFile(), tls.resolve(name + ".key").toFile());
        }
        if (identity.equals("wrong-server")) builder.overrideAuthority("foreign.example.test");
        return builder.sslContext(ssl.build()).build();
    }
    private static String token(String issuer, UUID subject, com.nimbusds.jose.jwk.RSAKey key) throws Exception {
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), new JWTClaimsSet.Builder()
                .issuer(issuer).subject(subject.toString()).audience("authenticated").claim("role", "authenticated")
                .issueTime(Date.from(Instant.now().minusSeconds(1))).expirationTime(Date.from(Instant.now().plusSeconds(600))).build());
        token.sign(new RSASSASigner(key)); return token.serialize();
    }
    private HttpResponse<String> post(String url, String token, String key, String body) throws Exception {
        return client.send(request(url, token, key, body), HttpResponse.BodyHandlers.ofString());
    }
    private HttpRequest request(String url, String token, String key, String body) {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("X-Owner-Id", UUID.randomUUID().toString());
        if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
        if (!key.isEmpty()) request.header("Idempotency-Key", key);
        return request.POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing isolated test setting " + name);
        return value;
    }
}
