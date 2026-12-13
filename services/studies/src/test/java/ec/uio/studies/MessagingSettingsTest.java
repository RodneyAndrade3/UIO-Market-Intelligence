package ec.uio.studies;

import ec.uio.studies.adapters.out.MessagingSettings;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MessagingSettingsTest {
    @Test void partialQaNeedsNoBrokerSettingsOrFactories() {
        var settings = MessagingSettings.from(new MockEnvironment()
                .withProperty("uio.environment", "qa").withProperty("uio.qa-stage", "partial")
                .withProperty("MESSAGING_PROFILE", "qa-partial").withProperty("uio.delivery.enabled", "false"));
        assertThat(settings.kafka()).isEmpty();
        assertThat(settings.rabbit()).isNull();
    }
    @Test void partialStageCannotEscapeQaOrEnableDelivery() {
        for (String environment : new String[]{"local", "test", "test-partial", "prod", "production"}) {
            assertThatThrownBy(() -> MessagingSettings.from(new MockEnvironment()
                    .withProperty("uio.environment", environment).withProperty("uio.qa-stage", "partial")
                    .withProperty("MESSAGING_PROFILE", "qa-partial").withProperty("uio.delivery.enabled", "false")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String enabled : new String[]{"true", ""}) {
            assertThatThrownBy(() -> MessagingSettings.from(new MockEnvironment()
                    .withProperty("uio.environment", "qa").withProperty("uio.qa-stage", "partial")
                    .withProperty("MESSAGING_PROFILE", "qa-partial").withProperty("uio.delivery.enabled", enabled)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", "qa")
                .withProperty("uio.qa-stage", "partial").withProperty("uio.delivery.enabled", "false")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.qa-stage", "unknown")))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void completeQaAndProductionStillRequireSecureEnabledMessaging() {
        for (String environment : new String[]{"qa", "prod", "production"}) {
            for (String profile : new String[]{"qa-partial", "local-isolated", "mtls"}) {
                assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", environment)
                        .withProperty("MESSAGING_PROFILE", profile).withProperty("uio.delivery.enabled", "false")))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
    private MockEnvironment base() {
        return new MockEnvironment().withProperty("uio.environment", "local")
                .withProperty("MESSAGING_PROFILE", "local-isolated")
                .withProperty("uio.delivery.kafka-bootstrap", "localhost:9092")
                .withProperty("uio.delivery.rabbit-host", "localhost")
                .withProperty("uio.delivery.rabbit-user", "synthetic-user")
                .withProperty("uio.delivery.rabbit-password", "synthetic-password")
                .withProperty("uio.delivery.rabbit-vhost", "uio-test")
                .withProperty("KAFKA_BOOTSTRAP_SERVERS", "kafka.synthetic.invalid:9093")
                .withProperty("RABBITMQ_HOST", "rabbit.synthetic.invalid").withProperty("RABBITMQ_PORT", "5671")
                .withProperty("RABBITMQ_USER", "synthetic-user").withProperty("RABBITMQ_PASSWORD", "synthetic-password")
                .withProperty("RABBITMQ_VHOST", "uio-qa");
    }
    @Test void isolatedLocalProfileIsExplicitAndKeepsSingleNodeDefaults() {
        var settings = MessagingSettings.from(base());
        assertThat(settings.kafka().get("security.protocol")).isEqualTo("PLAINTEXT");
        assertThat(settings.replication()).isEqualTo((short) 1);
        assertThat(settings.minIsr()).isEqualTo(1);
        assertThat(settings.rabbit().isSSL()).isFalse();
    }
    @Test void qaRejectsPlaintextUnknownModesAndDisabledDelivery() {
        for (String profile : new String[]{"local-isolated", "plaintext", "", "TLS"}) {
            assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", "qa")
                    .withProperty("MESSAGING_PROFILE", profile))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", "qa")
                .withProperty("MESSAGING_PROFILE", "mtls").withProperty("uio.delivery.enabled", "false")))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void qaRejectsIncompleteTlsWithoutLeakingValues() {
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", "qa")
                .withProperty("MESSAGING_PROFILE", "mtls")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("KAFKA_TLS_TRUSTSTORE")
                .hasMessageNotContaining("synthetic-password");
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.environment", "qa")
                .withProperty("MESSAGING_PROFILE", "mtls").withProperty("KAFKA_BOOTSTRAP_SERVERS", "")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("KAFKA_BOOTSTRAP_SERVERS");
    }
    @Test void rejectsInvalidNumbersAndDowngradedQaQuorum() {
        for (String rf : new String[]{"0", "-1", "32768", "no-number"}) {
            assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("KAFKA_REPLICATION_FACTOR", rf)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String isr : new String[]{"0", "2", "-1", "invalid"}) {
            assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("KAFKA_MIN_INSYNC_REPLICAS", isr)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("MESSAGING_PROFILE", "mtls")
                .withProperty("uio.environment", "qa").withProperty("KAFKA_REPLICATION_FACTOR", "1")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("quorum");
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("MESSAGING_PROFILE", "mtls")
                .withProperty("uio.environment", "qa").withProperty("KAFKA_MIN_INSYNC_REPLICAS", "1")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("quorum");
        assertThatThrownBy(() -> MessagingSettings.from(base().withProperty("uio.delivery.rabbit-port", "65536")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
