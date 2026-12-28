package ec.uio.evidence;

import ec.uio.evidence.adapters.in.EvidenceRpc;
import ec.uio.evidence.adapters.in.ServiceIdentityInterceptor;
import ec.uio.evidence.adapters.in.SourceRightsRpc;
import ec.uio.evidence.adapters.out.EstablishmentDestination;
import ec.uio.evidence.adapters.out.JdbcEvidenceStore;
import ec.uio.evidence.adapters.out.StudyContract;
import ec.uio.evidence.application.Destination;
import ec.uio.evidence.application.EvidenceService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.File;
import java.io.IOException;
import java.time.Clock;
import java.util.Optional;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class EvidenceConfiguration {
    @Bean
    JsonMapper evidenceJson() {
        return JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidenceStudiesChannel(@Value("${STUDIES_GRPC_HOST:studies}") String host,
                                          @Value("${STUDIES_GRPC_PORT:9091}") int port,
                                          @Value("${SERVICE_CERTIFICATE}") File certificate,
                                          @Value("${SERVICE_PRIVATE_KEY}") File key,
                                          @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) throws SSLException {
        return channel(host, port, certificate, key, ca);
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidenceGeographyChannel(@Value("${GEOGRAPHY_GRPC_HOST:geography-competition}") String host,
                                            @Value("${GEOGRAPHY_GRPC_PORT:9091}") int port,
                                            @Value("${SERVICE_CERTIFICATE}") File certificate,
                                            @Value("${SERVICE_PRIVATE_KEY}") File key,
                                            @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) throws SSLException {
        return channel(host, port, certificate, key, ca);
    }

    @Bean
    EvidenceService evidenceService(JdbcTemplate jdbc, TransactionTemplate tx, JsonMapper json,
                                    @Qualifier("evidenceStudiesChannel") ManagedChannel studies,
                                    @Qualifier("evidenceGeographyChannel") ManagedChannel geography,
                                    @Qualifier("priceDestination") Optional<Destination> prices,
                                    @Qualifier("supplierDestination") Optional<Destination> suppliers) {
        Destination pending = (publication, actor) -> new Destination.Pending();
        var establishments = new EstablishmentDestination(geography);
        Destination router = (publication, actor) -> switch (publication.type()) {
            case ESTABLISHMENT -> establishments.apply(publication, actor);
            case PRICE -> prices.orElse(pending).apply(publication, actor);
            case SUPPLIER -> suppliers.orElse(pending).apply(publication, actor);
        };
        return new EvidenceService(new JdbcEvidenceStore(jdbc, tx, json), new StudyContract(studies),
                router, Clock.systemUTC());
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server evidenceServer(EvidenceService evidence, JsonMapper json, @Value("${EVIDENCE_GRPC_PORT:9091}") int port,
                          @Value("${SERVICE_CERTIFICATE}") File certificate,
                          @Value("${SERVICE_PRIVATE_KEY}") File key,
                          @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) throws IOException {
        var tls = GrpcSslContexts.forServer(certificate, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(5_100_000)
                .addService(ServerInterceptors.intercept(new EvidenceRpc(evidence, json),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-01")))
                .addService(ServerInterceptors.intercept(new SourceRightsRpc(evidence),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-05", "spiffe://uio/ms-06",
                                "spiffe://uio/ms-08"))).build();
    }

    static ManagedChannel channel(String host, int port, File certificate, File key, File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return NettyChannelBuilder.forAddress(host, port).sslContext(tls).build();
    }
}
