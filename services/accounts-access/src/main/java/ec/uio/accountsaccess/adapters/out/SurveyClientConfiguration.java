package ec.uio.accountsaccess.adapters.out;

import ec.uio.contracts.surveys.v1.SurveysGrpc;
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
@ConditionalOnProperty(name = "uio.surveys.enabled", havingValue = "true")
public class SurveyClientConfiguration {
    @Bean(destroyMethod = "close")
    SurveyChannel surveysChannel(@Value("${uio.surveys.host}") String host,
                                          @Value("${uio.surveys.port:9091}") int port,
                                          @Value("${uio.studies.certificate}") File certificate,
                                          @Value("${uio.studies.private-key}") File key,
                                          @Value("${uio.studies.trust-certificate}") File ca) throws SSLException {
        var tls = GrpcSslContexts.forClient().trustManager(ca).keyManager(certificate, key).build();
        return new SurveyChannel(NettyChannelBuilder.forAddress(host, port).sslContext(tls)
                .maxInboundMessageSize(8 * 1024 * 1024).build());
    }

    @Bean
    SurveysGrpc.SurveysBlockingStub surveysClient(SurveyChannel connection) {
        return SurveysGrpc.newBlockingStub(connection.channel());
    }

    record SurveyChannel(ManagedChannel channel) implements AutoCloseable {
        @Override
        public void close() {
            channel.shutdownNow();
        }
    }
}
