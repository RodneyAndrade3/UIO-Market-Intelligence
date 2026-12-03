package ec.uio.studies;

import ec.uio.studies.adapters.in.DeliveryRuntime;
import ec.uio.studies.adapters.out.MessagingSettings;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.security.KeyStore;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.env.MapPropertySource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@Tag("delivery")
@EnabledIfEnvironmentVariable(named = "DELIVERY_MTLS", matches = "true")
class MessagingTlsIntegrationTest {
    @Test void qaUsesSecureDefaultsAndRejectsMissingCorruptAndWrongPasswordStores() {
        var env = DeliveryTestConnections.environment();
        env.getPropertySources().addFirst(new MapPropertySource("qa", Map.of(
                "uio.environment", "qa", "KAFKA_REPLICATION_FACTOR", "3", "KAFKA_MIN_INSYNC_REPLICAS", "2",
                "KAFKA_BOOTSTRAP_SERVERS", System.getenv("DELIVERY_KAFKA"), "RABBITMQ_HOST", "localhost",
                "RABBITMQ_PORT", System.getenv("DELIVERY_RABBIT_PORT"), "RABBITMQ_VHOST", "uio-test",
                "RABBITMQ_USER", System.getenv("DELIVERY_RABBIT_USER"), "RABBITMQ_PASSWORD", System.getenv("DELIVERY_RABBIT_PASSWORD"))));
        var settings = MessagingSettings.from(env);
        assertThat(settings.replication()).isEqualTo((short) 3); assertThat(settings.minIsr()).isEqualTo(2);
        for (String broker : new String[]{"KAFKA", "RABBITMQ"}) {
            for (String store : new String[]{"TRUSTSTORE", "KEYSTORE"}) {
                String name = broker + "_TLS_" + store;
                for (String invalidPath : new String[]{"", "missing-synthetic-store", System.getenv("DELIVERY_TLS_DIR") + "/ca.crt"}) {
                    env.getPropertySources().addFirst(new MapPropertySource("invalid", Map.of(name, invalidPath)));
                    assertThatThrownBy(() -> MessagingSettings.from(env)).isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining(name).hasMessageNotContaining(System.getenv("TEST_DB_PASSWORD"));
                }
                env.getPropertySources().remove("invalid");
                env.getPropertySources().addFirst(new MapPropertySource("invalid", Map.of(name + "_PASSWORD", "wrong-password")));
                assertThatThrownBy(() -> MessagingSettings.from(env)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(name);
                env.getPropertySources().remove("invalid");
            }
        }
    }
    @Test void validMutualTlsConnectsAndVerifiesExistingTopic() throws Exception {
        var settings = DeliveryTestConnections.settings();
        assertThat(settings.kafka().get("ssl.endpoint.identification.algorithm")).isEqualTo("https");
        assertThat(settings.rabbit().isSSL()).isTrue();
        try (var connection = settings.rabbit().newConnection(); var channel = connection.createChannel()) {
            assertThat(channel.isOpen()).isTrue();
        }
        try (var runtime = runtime("test-" + UUID.randomUUID().toString().substring(0, 8), (short) 1, 1)) {
            runtime.ensureTopic(); runtime.ensureTopic();
        }
    }
    @Test void kafkaAdminProducerAndConsumerRejectWrongCa() {
        var properties = config(); properties.put("ssl.truststore.location", System.getenv("DELIVERY_WRONG_TRUSTSTORE"));
        rejectKafka(properties);
    }
    @Test void kafkaAdminProducerAndConsumerRejectWrongHostname() {
        var properties = config();
        properties.put("bootstrap.servers", properties.get("bootstrap.servers").toString().replace("localhost", "127.0.0.1"));
        rejectKafka(properties);
    }
    @Test void kafkaRequiresClientCertificate() {
        var properties = config(); properties.keySet().removeIf(key -> key.startsWith("ssl.keystore.") || key.equals("ssl.key.password"));
        rejectKafka(properties);
    }
    private static void rejectKafka(Map<String, Object> properties) {
        try (var admin = Admin.create(properties)) {
            assertThatThrownBy(() -> admin.describeCluster().nodes().get(10, TimeUnit.SECONDS)).isInstanceOf(Exception.class);
        }
        try (var producer = new KafkaProducer<String, String>(properties, new StringSerializer(), new StringSerializer())) {
            assertThatThrownBy(() -> producer.send(new ProducerRecord<>("rejected-transport", "key", "synthetic"))
                    .get(10, TimeUnit.SECONDS)).isInstanceOf(Exception.class);
        }
        var consumerProperties = new HashMap<>(properties); consumerProperties.put("group.id", UUID.randomUUID().toString());
        try (var consumer = new KafkaConsumer<String, String>(consumerProperties, new StringDeserializer(), new StringDeserializer())) {
            // listTopics forces authenticated metadata without depending on any topic or records existing.
            assertThatThrownBy(() -> consumer.listTopics(Duration.ofSeconds(10))).isInstanceOf(Exception.class);
        }
    }
    @Test void rabbitRejectsWrongCaHostnameMissingCertificateAndWrongCredentials() throws Exception {
        var wrongHost = DeliveryTestConnections.settings().rabbit(); wrongHost.setHost("127.0.0.1");
        assertThatThrownBy(wrongHost::newConnection).isInstanceOf(Exception.class);
        var wrongPassword = DeliveryTestConnections.settings().rabbit(); wrongPassword.setPassword(UUID.randomUUID().toString());
        assertThatThrownBy(wrongPassword::newConnection).isInstanceOf(Exception.class);
        var wrongCa = DeliveryTestConnections.settings().rabbit();
        wrongCa.useSslProtocol(context(System.getenv("DELIVERY_WRONG_TRUSTSTORE"))); wrongCa.enableHostnameVerification();
        assertThatThrownBy(wrongCa::newConnection).isInstanceOf(Exception.class);
        var noCertificate = DeliveryTestConnections.settings().rabbit();
        noCertificate.useSslProtocol(context(System.getenv("RABBITMQ_TLS_TRUSTSTORE"))); noCertificate.enableHostnameVerification();
        assertThatThrownBy(noCertificate::newConnection).isInstanceOf(Exception.class);
    }
    @Test void existingWrongReplicationOrMinIsrIsRejectedWithoutAcceptingWork() throws Exception {
        for (boolean wrongReplication : new boolean[]{true, false}) {
            String environment = "test-" + UUID.randomUUID().toString().substring(0, 8);
            String topic = "uio." + environment + ".studies.StudyCreated.v1";
            try (var admin = Admin.create(config())) {
                admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1).configs(Map.of("min.insync.replicas", "1"))))
                        .all().get(10, TimeUnit.SECONDS);
            }
            try (var runtime = runtime(environment, wrongReplication ? (short) 3 : (short) 1, wrongReplication ? 1 : 2)) {
                assertThatThrownBy(runtime::ensureTopic).isInstanceOf(IllegalStateException.class).hasMessageContaining("Incompatible");
                assertThatThrownBy(runtime::ensureTopic).isInstanceOf(IllegalStateException.class);
            }
        }
    }
    private static DeliveryRuntime runtime(String environment, short rf, int isr) {
        var settings = DeliveryTestConnections.settings();
        return new DeliveryRuntime(mock(ec.uio.studies.application.DeliveryStore.class), settings.kafka(), environment, settings.rabbit(), rf, isr);
    }
    private static Map<String, Object> config() {
        var properties = new HashMap<String, Object>(DeliveryTestConnections.settings().kafka());
        properties.putAll(Map.of("default.api.timeout.ms", 5000, "request.timeout.ms", 3000,
                "max.block.ms", 5000, "delivery.timeout.ms", 6000));
        return properties;
    }
    private static SSLContext context(String truststore) throws Exception {
        var trust = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(Path.of(truststore))) {
            trust.load(input, System.getenv("RABBITMQ_TLS_TRUSTSTORE_PASSWORD").toCharArray());
        }
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var context = SSLContext.getInstance("TLS"); context.init(null, tm.getTrustManagers(), null); return context;
    }
}
