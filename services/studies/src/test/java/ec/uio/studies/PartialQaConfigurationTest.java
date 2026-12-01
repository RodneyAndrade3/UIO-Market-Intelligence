package ec.uio.studies;

import ec.uio.studies.adapters.in.DeliveryConfiguration;
import ec.uio.studies.adapters.in.DeliveryRuntime;
import ec.uio.studies.adapters.out.MessagingSettings;
import ec.uio.studies.application.DeliveryStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class PartialQaConfigurationTest {
    @Test void qaContextStartsWithoutDeliveryWorkersClientsOrMessagingFiles() {
        new ApplicationContextRunner().withUserConfiguration(DeliveryConfiguration.class)
                .withPropertyValues("uio.environment=qa", "uio.qa-stage=partial", "MESSAGING_PROFILE=qa-partial",
                        "uio.delivery.enabled=false", "KAFKA_TLS_TRUSTSTORE=/absent/synthetic.p12",
                        "RABBITMQ_TLS_KEYSTORE=/absent/synthetic.p12")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(MessagingSettings.class)
                            .doesNotHaveBean(DeliveryRuntime.class).doesNotHaveBean(DeliveryStore.class);
                    assertThat(context.getBean(MessagingSettings.class).kafka()).isEmpty();
                    assertThat(context.getBean(MessagingSettings.class).rabbit()).isNull();
                });
    }
}
