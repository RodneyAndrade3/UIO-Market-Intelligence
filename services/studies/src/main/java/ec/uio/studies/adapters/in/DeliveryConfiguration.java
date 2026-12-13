package ec.uio.studies.adapters.in;

import ec.uio.studies.adapters.out.JdbcDeliveryStore;
import ec.uio.studies.adapters.out.MessagingSettings;
import ec.uio.studies.application.DeliveryStore;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableScheduling
public class DeliveryConfiguration {
    @Bean MessagingSettings messagingSettings(Environment environment) { return MessagingSettings.from(environment); }
    @Bean
    @ConditionalOnProperty(name = "uio.delivery.enabled", havingValue = "true")
    DeliveryStore deliveryStore(JdbcTemplate jdbc, TransactionTemplate transaction,
            @Value("${uio.environment}") String environment) {
        return new JdbcDeliveryStore(jdbc, transaction, environment, 5, Duration.ofSeconds(2), Duration.ofSeconds(60));
    }
    @Bean
    @ConditionalOnProperty(name = "uio.delivery.enabled", havingValue = "true")
    DeliveryRuntime deliveryRuntime(DeliveryStore store, @Value("${uio.environment}") String environment,
            MessagingSettings settings) {
        return new DeliveryRuntime(store, settings.kafka(), environment, settings.rabbit(), settings.replication(), settings.minIsr());
    }
}
