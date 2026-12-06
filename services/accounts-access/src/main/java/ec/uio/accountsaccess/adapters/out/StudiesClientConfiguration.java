package ec.uio.accountsaccess.adapters.out;

import ec.uio.accountsaccess.application.CreateStudyGateway;
import ec.uio.accountsaccess.application.NotificationResultGateway;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.File;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
public class StudiesClientConfiguration {
    @Lazy
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel studiesChannel(@Value("${uio.studies.host:studies}") String host,
                                  @Value("${uio.studies.port:9091}") int port,
                                  @Value("${uio.studies.certificate}") File certificate,
                                  @Value("${uio.studies.private-key}") File privateKey,
                                  @Value("${uio.studies.trust-certificate}") File trustCertificate) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(trustCertificate).keyManager(certificate, privateKey).build()).build();
    }
    @Bean CreateStudyGateway createStudyGateway(@Lazy @Qualifier("studiesChannel") ManagedChannel channel) { return new GrpcStudyGateway(channel); }
    @Bean NotificationResultGateway notificationResultGateway(@Lazy @Qualifier("studiesChannel") ManagedChannel channel) {
        return new GrpcNotificationResultGateway(channel);
    }
}
