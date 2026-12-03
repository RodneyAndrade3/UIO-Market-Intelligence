package ec.uio.accountsaccess;

import ec.uio.accountsaccess.adapters.out.GrpcStudyGateway;
import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("study-restart")
class StudyRestartTest {
    @Test void originalReceiptSurvivesPackagedServiceRestart() throws Exception {
        Path tls = Path.of(System.getenv("TEST_TLS_DIR"));
        var json = new JsonMapper();
        var original = json.readValue(Files.readString(tls.getParent().resolve("created-study.json")), CreateStudyGateway.Study.class);
        var channel = NettyChannelBuilder.forAddress("localhost", Integer.parseInt(System.getenv("TEST_STUDIES_PORT")))
                .sslContext(GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile())
                        .keyManager(tls.resolve("accounts.crt").toFile(), tls.resolve("accounts.key").toFile()).build()).build();
        try {
            var actor = new Account(UUID.fromString(original.ownerAccountId()),
                    new ExternalIdentity("https://synthetic-provider.example.test/auth/v1", UUID.randomUUID()), true, true, Set.of(Account.Role.STUDY_OWNER));
            var replay = new GrpcStudyGateway(channel).create(actor, "rest-key", new CreateStudyGateway.Input(
                    original.businessIdea(), original.objective(), original.geographicReference(), original.geographicVersion(),
                    original.proposedAudience()), UUID.randomUUID().toString());
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.study()).isEqualTo(original);
        } finally { channel.shutdownNow().awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS); }
    }
}
