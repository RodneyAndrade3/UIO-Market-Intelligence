package ec.uio.surveys;

import ec.uio.surveys.adapters.in.ServiceIdentityInterceptor;
import ec.uio.surveys.adapters.in.SurveyRpc;
import ec.uio.surveys.adapters.out.PostgresPublications;
import ec.uio.surveys.adapters.out.PostgresQuestionnaires;
import ec.uio.surveys.adapters.out.StudyAuthorization;
import ec.uio.surveys.application.Publications;
import ec.uio.surveys.application.SurveyDrafts;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.File;
import java.time.Clock;
import javax.net.ssl.SSLException;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class SurveyConfiguration {
    private final File cert;
    private final File key;
    private final File ca;

    SurveyConfiguration(@Value("${SERVICE_CERTIFICATE}") File cert, @Value("${SERVICE_PRIVATE_KEY}") File key,
                        @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) {
        this.cert = cert;
        this.key = key;
        this.ca = ca;
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel studiesChannel(@Value("${STUDIES_GRPC_HOST:studies}") String host,
                                  @Value("${STUDIES_GRPC_PORT:9091}") int port) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(ca).keyManager(cert, key).build()).build();
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    @DependsOnDatabaseInitialization
    Server surveysServer(ManagedChannel studiesChannel, DataSource database,
                         @Value("${SURVEYS_ATTEMPTS_PER_MINUTE:120}") int attemptsPerMinute,
                         @Value("${SURVEYS_GRPC_PORT:9091}") int port) throws SSLException {
        var clock = Clock.systemUTC();
        var drafts = new SurveyDrafts(new PostgresQuestionnaires(database), clock);
        var store = new PostgresPublications(database, clock, attemptsPerMinute);
        var rpc = new SurveyRpc(new StudyAuthorization(studiesChannel), new Publications(drafts, store));
        var tls = GrpcSslContexts.forServer(cert, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(256 * 1024)
                .addService(ServerInterceptors.intercept(rpc, new ServiceIdentityInterceptor("spiffe://uio/ms-01")))
                .build();
    }
}
