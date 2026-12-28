package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.audit.v1.AuditRetentionGrpc;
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
@ConditionalOnProperty(name = "uio.audit.enabled", havingValue = "true")
public class AuditClientConfiguration {
    @Bean
    AuditTarget auditTarget(@Value("${UIO_ENVIRONMENT:local}") String environment,
                            @Value("${uio.audit.host:127.0.0.1}") String host,
                            @Value("${uio.audit.port}") int port) {
        return AuditTarget.resolve(environment, host, port);
    }

    @Bean(destroyMethod = "close")
    AuditChannel auditChannel(AuditTarget target, @Value("${uio.audit.port}") int port,
                              @Value("${uio.studies.certificate}") File certificate,
                              @Value("${uio.studies.private-key}") File key,
                              @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new AuditChannel(NettyChannelBuilder.forAddress(target.host(), port)
                .sslContext(tls).maxInboundMessageSize(8192).build());
    }

    @Bean
    AuditRetentionGrpc.AuditRetentionBlockingStub auditReader(AuditChannel connection) {
        return AuditRetentionGrpc.newBlockingStub(connection.channel());
    }

    record AuditChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() { channel.shutdownNow(); }
    }
}
