package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.suppliers.v1.SuppliersGrpc;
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
@ConditionalOnProperty("uio.suppliers.host")
public class SupplierClientConfiguration {
    @Bean(destroyMethod = "close")
    SupplierChannel suppliersChannel(@Value("${uio.suppliers.host}") String host,
                                     @Value("${uio.suppliers.port:9091}") int port,
                                     @Value("${uio.studies.certificate}") File certificate,
                                     @Value("${uio.studies.private-key}") File key,
                                     @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new SupplierChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(8 * 1024 * 1024).build());
    }

    @Bean
    SuppliersGrpc.SuppliersBlockingStub suppliersClient(SupplierChannel connection) {
        return SuppliersGrpc.newBlockingStub(connection.channel());
    }

    record SupplierChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
