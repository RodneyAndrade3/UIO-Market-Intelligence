package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.evidence.v1.SourcesEvidenceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.File;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty("uio.evidence.host")
public class EvidenceClientConfiguration {
    @Bean(destroyMethod = "close")
    EvidenceChannel sourcesEvidenceChannel(@Value("${uio.evidence.host}") String host,
                                          @Value("${uio.evidence.port:9091}") int port,
                                          @Value("${uio.studies.certificate}") File certificate,
                                          @Value("${uio.studies.private-key}") File key,
                                          @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new EvidenceChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(8 * 1024 * 1024).build());
    }

    @Bean
    SourcesEvidenceGrpc.SourcesEvidenceBlockingStub evidenceClient(EvidenceChannel connection) {
        return SourcesEvidenceGrpc.newBlockingStub(connection.channel());
    }

    record EvidenceChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
