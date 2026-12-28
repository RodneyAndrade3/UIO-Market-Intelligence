package ec.uio.studies.adapters.in;

import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.application.ScopeCatalog;
import ec.uio.studies.application.StudyStore;
import ec.uio.studies.application.StudyScopeLookup;
import ec.uio.studies.application.NotificationResults;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.File;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class GrpcConfiguration {
    @Bean CreateStudy createStudy(ScopeCatalog scopes, StudyStore store) { return new CreateStudy(scopes, store); }
    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server studiesGrpcServer(StudyStore store, CreateStudy useCase, NotificationResults results, StudyScopeLookup studyLookup,
                             ScopeCatalog scopes, @Value("${uio.grpc.port:9091}") int port,
                             @Value("${uio.grpc.certificate}") File certificate,
                             @Value("${uio.grpc.private-key}") File privateKey,
                             @Value("${uio.grpc.trust-certificate}") File trustCertificate) throws IOException {
        var tls = GrpcSslContexts.forServer(certificate, privateKey).trustManager(trustCertificate)
                .clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(tls).maxInboundMessageSize(32 * 1024)
                .addService(ServerInterceptors.intercept(new StudiesGrpcService(useCase, results, store),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-01")))
                .addService(ServerInterceptors.intercept(new StudyAuthorizationGrpcService(studyLookup, scopes),
                        new ServiceIdentityInterceptor("spiffe://uio/ms-03", "spiffe://uio/ms-04",
                                "spiffe://uio/ms-05", "spiffe://uio/ms-06", "spiffe://uio/ms-07",
                                "spiffe://uio/ms-08", "spiffe://uio/ms-09"))).build();
    }
}
