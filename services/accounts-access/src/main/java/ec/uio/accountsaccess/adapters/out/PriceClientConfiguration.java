package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.prices.v1.PricesGrpc;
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
@ConditionalOnProperty("uio.prices.host")
public class PriceClientConfiguration {
    @Bean(destroyMethod = "close")
    PriceChannel pricesChannel(@Value("${uio.prices.host}") String host,
                               @Value("${uio.prices.port:9091}") int port,
                               @Value("${uio.studies.certificate}") File certificate,
                               @Value("${uio.studies.private-key}") File key,
                               @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new PriceChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(8 * 1024 * 1024).build());
    }

    @Bean
    PricesGrpc.PricesBlockingStub pricesClient(PriceChannel connection) {
        return PricesGrpc.newBlockingStub(connection.channel());
    }

    record PriceChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
