package ec.uio.geography.adapters.in;

import ec.uio.geography.adapters.out.GrpcStudyAuthorizer;
import ec.uio.geography.application.GeographicSource;
import ec.uio.geography.application.GeographyStore;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.application.SpatialQueries;
import ec.uio.geography.application.StudySource;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.File;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration
class GeographyGrpcConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel authorizationChannel(@Value("${uio.studies.host}") String host,
            @Value("${uio.studies.port}") int port, @Value("${uio.grpc.certificate}") File certificate,
            @Value("${uio.grpc.private-key}") File key, @Value("${uio.grpc.trust-certificate}") File ca)
            throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(ca).keyManager(certificate, key).build()).build();
    }

    @Bean
    GeographyUseCases geography(ManagedChannel channel, GeographyStore store,
                                GeographicSource source, SpatialQueries spatial, StudySource studySource) {
        return new GeographyUseCases(new GrpcStudyAuthorizer(channel), store, source, spatial, studySource);
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server geographyServer(GeographyUseCases useCases, ObjectMapper json, @Value("${uio.grpc.port}") int port,
            @Value("${uio.grpc.certificate}") File certificate, @Value("${uio.grpc.private-key}") File key,
            @Value("${uio.grpc.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forServer(certificate, key).trustManager(ca).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(128 * 1024)
                .addService(ServerInterceptors.intercept(new GeographyGrpcService(useCases, json),
                        new WorkloadIdentity("spiffe://uio/ms-01")))
                .addService(ServerInterceptors.intercept(new EstablishmentGrpcService(useCases),
                        new WorkloadIdentity("spiffe://uio/ms-04")))
                .addService(ServerInterceptors.intercept(new EstablishmentLookupService(useCases),
                        new WorkloadIdentity("spiffe://uio/ms-05"))).build();
    }
}
