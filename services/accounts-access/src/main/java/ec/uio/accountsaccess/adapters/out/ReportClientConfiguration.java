package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.reports.v1.ReportsGrpc;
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
@ConditionalOnProperty(name = "uio.reports.enabled", havingValue = "true")
public class ReportClientConfiguration {
    @Bean(destroyMethod = "close")
    ReportChannel reportsChannel(@Value("${uio.reports.host}") String host,
                                 @Value("${uio.reports.port:9091}") int port,
                                 @Value("${uio.studies.certificate}") File certificate,
                                 @Value("${uio.studies.private-key}") File key,
                                 @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new ReportChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(21 * 1024 * 1024).build());
    }

    @Bean
    ReportsGrpc.ReportsBlockingStub reportsClient(ReportChannel connection) {
        return ReportsGrpc.newBlockingStub(connection.channel());
    }

    record ReportChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
