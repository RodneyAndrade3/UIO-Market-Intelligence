package ec.uio.studies.adapters.in;

import ec.uio.studies.adapters.out.JdbcDeliveryStore;
import ec.uio.studies.adapters.out.RabbitCommandPublisher;
import ec.uio.studies.application.DeliveryStore;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "uio.delivery.enabled", havingValue = "true")
public class DeliveryConfiguration {
    @Bean DeliveryStore deliveryStore(JdbcTemplate jdbc, TransactionTemplate transaction,
            @Value("${uio.environment}") String environment) {
        return new JdbcDeliveryStore(jdbc, transaction, environment, 5, Duration.ofSeconds(2), Duration.ofSeconds(60));
    }
    @Bean DeliveryRuntime deliveryRuntime(DeliveryStore store, @Value("${uio.environment}") String environment,
            @Value("${uio.delivery.kafka-bootstrap}") String bootstrap,
            @Value("${uio.delivery.rabbit-host}") String host, @Value("${uio.delivery.rabbit-port}") int port,
            @Value("${uio.delivery.rabbit-user}") String user, @Value("${uio.delivery.rabbit-password}") String password,
            @Value("${uio.delivery.rabbit-vhost}") String vhost) {
        return new DeliveryRuntime(store, bootstrap, environment, RabbitCommandPublisher.factory(host, port, user, password, vhost));
    }
}
