package ec.uio.suppliers.adapters.in;

import ec.uio.suppliers.adapters.out.StudyGate;
import ec.uio.suppliers.application.SupplierService;
import ec.uio.suppliers.application.SupplierStore;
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
import tools.jackson.databind.ObjectMapper;

@Configuration
class SuppliersGrpcConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel authorizationChannel(@Value("${uio.studies.host}") String host,
            @Value("${uio.studies.port}") int port, @Value("${uio.grpc.certificate}") File certificate,
            @Value("${uio.grpc.private-key}") File key, @Value("${uio.grpc.trust-certificate}") File ca)
            throws SSLException {
        return channel(host, port, certificate, key, ca);
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidenceChannel(@Value("${EVIDENCE_GRPC_HOST:sources-evidence}") String host,
            @Value("${EVIDENCE_GRPC_PORT:9091}") int port, @Value("${uio.grpc.certificate}") File certificate,
            @Value("${uio.grpc.private-key}") File key, @Value("${uio.grpc.trust-certificate}") File ca)
            throws SSLException {
        return channel(host, port, certificate, key, ca);
    }

    private ManagedChannel channel(String host, int port, File certificate, File key, File ca) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(ca).keyManager(certificate, key).build()).build();
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server suppliersServer(@Qualifier("authorizationChannel") ManagedChannel channel,
            @Qualifier("evidenceChannel") ManagedChannel evidence, SupplierStore store, ObjectMapper json,
            @Value("${uio.grpc.port}") int port, @Value("${uio.grpc.certificate}") File certificate,
            @Value("${uio.grpc.private-key}") File key, @Value("${uio.grpc.trust-certificate}") File ca)
            throws SSLException {
        var tls = GrpcSslContexts.forServer(certificate, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        var authority = new StudyGate(channel, evidence);
        var service = new SupplierService(store, Clock.systemUTC());
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(8 * 1024 * 1024)
                .addService(ServerInterceptors.intercept(new SupplierQueries(authority, service, json),
                        new WorkloadIdentity("spiffe://uio/ms-01")))
                .addService(ServerInterceptors.intercept(new SupplierPublication(authority, service),
                        new WorkloadIdentity("spiffe://uio/ms-04"))).build();
    }
}
