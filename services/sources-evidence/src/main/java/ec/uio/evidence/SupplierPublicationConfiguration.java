package ec.uio.evidence;

import ec.uio.evidence.adapters.out.SupplierDestination;
import ec.uio.evidence.application.Destination;
import io.grpc.ManagedChannel;
import java.io.File;
import javax.net.ssl.SSLException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty("suppliers.grpc.host")
class SupplierPublicationConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel evidenceSuppliersChannel(@Value("${suppliers.grpc.host}") String host,
                                          @Value("${suppliers.grpc.port:9091}") int port,
                                          @Value("${SERVICE_CERTIFICATE}") File certificate,
                                          @Value("${SERVICE_PRIVATE_KEY}") File key,
                                          @Value("${SERVICE_TRUST_CERTIFICATE}") File ca) throws SSLException {
        return EvidenceConfiguration.channel(host, port, certificate, key, ca);
    }

    @Bean
    Destination supplierDestination(@Qualifier("evidenceSuppliersChannel") ManagedChannel channel) {
        return new SupplierDestination(channel);
    }
}
