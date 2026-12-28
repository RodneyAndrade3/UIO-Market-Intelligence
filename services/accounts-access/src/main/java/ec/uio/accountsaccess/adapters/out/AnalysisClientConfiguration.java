package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.analysis.v1.GapAnalysisGrpc;
import ec.uio.contracts.studies.v1.StudiesGrpc;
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
@ConditionalOnProperty(name = "uio.analysis.enabled", havingValue = "true")
public class AnalysisClientConfiguration {
    @Bean(destroyMethod = "close")
    AnalysisChannel analysisChannel(@Value("${uio.analysis.host}") String host,
                                    @Value("${uio.analysis.port:9091}") int port,
                                    @Value("${uio.studies.certificate}") File certificate,
                                    @Value("${uio.studies.private-key}") File key,
                                    @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new AnalysisChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(8 * 1024 * 1024).build());
    }

    @Bean
    GapAnalysisGrpc.GapAnalysisBlockingStub analysisClient(AnalysisChannel connection) {
        return GapAnalysisGrpc.newBlockingStub(connection.channel());
    }

    @Bean
    StudiesGrpc.StudiesBlockingStub analysisStudiesClient(@Qualifier("studiesChannel") ManagedChannel channel) {
        return StudiesGrpc.newBlockingStub(channel);
    }

    record AnalysisChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
