package ec.uio.prices;

import ec.uio.prices.adapters.in.PublicationRpc;
import ec.uio.prices.adapters.in.QueriesRpc;
import ec.uio.prices.adapters.in.ServiceIdentityInterceptor;
import ec.uio.prices.adapters.out.JdbcPriceStore;
import ec.uio.prices.adapters.out.StudyContracts;
import ec.uio.prices.application.PriceService;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Configuration
class PriceConfiguration {
    private final File cert;
    private final File key;
    private final File ca;

    PriceConfiguration(@Value("${SERVICE_CERTIFICATE}") File cert, @Value("${SERVICE_PRIVATE_KEY}") File key,
                       @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) {
        this.cert = cert;
        this.key = key;
        this.ca = ca;
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel studiesChannel(@Value("${STUDIES_GRPC_HOST:studies}") String host,
                                  @Value("${STUDIES_GRPC_PORT:9091}") int port) throws SSLException {
        return channel(host, port);
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel geographyChannel(@Value("${GEOGRAPHY_GRPC_HOST:geography-competition}") String host,
                                    @Value("${GEOGRAPHY_GRPC_PORT:9091}") int port) throws SSLException {
        return channel(host, port);
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidenceChannel(@Value("${EVIDENCE_GRPC_HOST:sources-evidence}") String host,
                                   @Value("${EVIDENCE_GRPC_PORT:9091}") int port) throws SSLException {
        return channel(host, port);
    }

    private ManagedChannel channel(String host, int port) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(ca).keyManager(cert, key).build()).build();
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server pricesServer(@Qualifier("studiesChannel") ManagedChannel studies,
                        @Qualifier("geographyChannel") ManagedChannel geography,
                        @Qualifier("evidenceChannel") ManagedChannel evidence,
                        JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json,
                        @Value("${PRICES_GRPC_PORT:9091}") int port) throws SSLException {
        var contracts = new StudyContracts(studies, geography, evidence);
        var prices = new PriceService(new JdbcPriceStore(jdbc, tx, json), Clock.systemUTC());
        var tls = GrpcSslContexts.forServer(cert, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(10_000_000)
                .addService(ServerInterceptors.intercept(new PublicationRpc(prices, contracts),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-04")))
                .addService(ServerInterceptors.intercept(new QueriesRpc(prices, contracts, json),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-01"))).build();
    }
}
