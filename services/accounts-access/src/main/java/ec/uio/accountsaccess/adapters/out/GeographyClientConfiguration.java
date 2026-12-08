package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.geography.v1.GeographyGrpc;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.File;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "uio.geography.enabled", havingValue = "true")
class GeographyClientConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel geographyChannel(@Value("${uio.geography.host:geography-competition}") String host,
            @Value("${uio.geography.port:9091}") int port, @Value("${uio.studies.certificate}") File certificate,
            @Value("${uio.studies.private-key}") File privateKey,
            @Value("${uio.studies.trust-certificate}") File trustCertificate) throws SSLException {
        return NettyChannelBuilder.forAddress(host, port).sslContext(GrpcSslContexts.forClient()
                .trustManager(trustCertificate).keyManager(certificate, privateKey).build()).build();
    }

    @Bean
    GeographyGrpc.GeographyBlockingStub geographyClient(@Qualifier("geographyChannel") ManagedChannel channel) {
        return GeographyGrpc.newBlockingStub(channel);
    }
}
