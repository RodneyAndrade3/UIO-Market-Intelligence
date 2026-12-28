package ec.uio.analysis;

import ec.uio.analysis.adapters.in.GapRpc;
import ec.uio.analysis.adapters.in.ServiceIdentityInterceptor;
import ec.uio.analysis.adapters.in.SnapshotRpc;
import ec.uio.analysis.adapters.out.AnalysisJournal;
import ec.uio.analysis.adapters.out.StudyChecks;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class AnalysisConfiguration {
    private final File cert;
    private final File key;
    private final File ca;

    AnalysisConfiguration(@Value("${SERVICE_CERTIFICATE}") File cert, @Value("${SERVICE_PRIVATE_KEY}") File key,
                          @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) {
        this.cert = cert;
        this.key = key;
        this.ca = ca;
    }

    private ManagedChannel channel(String host, int port) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(ca).keyManager(cert, key).build()).build();
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel studies(@Value("${STUDIES_GRPC_HOST:studies}") String host,
                           @Value("${STUDIES_GRPC_PORT:9091}") int port) throws SSLException {
        return channel(host, port);
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidence(@Value("${EVIDENCE_GRPC_HOST:sources-evidence}") String host,
                            @Value("${EVIDENCE_GRPC_PORT:9091}") int port) throws SSLException {
        return channel(host, port);
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    @DependsOnDatabaseInitialization
    Server analysisServer(@Qualifier("studies") ManagedChannel studiesChannel,
                          @Qualifier("evidence") ManagedChannel evidenceChannel,
                          JdbcTemplate jdbc, TransactionTemplate tx,
                          @Value("${ANALYSIS_GRPC_PORT:9091}") int port) throws SSLException {
        var clock = Clock.systemUTC();
        var checks = new StudyChecks(studiesChannel, evidenceChannel);
        var journal = new AnalysisJournal(jdbc, tx, clock);
        var tls = GrpcSslContexts.forServer(cert, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(512 * 1024)
                .addService(ServerInterceptors.intercept(new GapRpc(checks, journal, clock),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-01")))
                .addService(ServerInterceptors.intercept(new SnapshotRpc(checks, journal),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-09")))
                .build();
    }
}
