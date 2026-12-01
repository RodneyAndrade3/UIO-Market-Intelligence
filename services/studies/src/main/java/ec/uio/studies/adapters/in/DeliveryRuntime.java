package ec.uio.studies.adapters.in;

import com.rabbitmq.client.ConnectionFactory;
import ec.uio.studies.adapters.out.KafkaFactPublisher;
import ec.uio.studies.adapters.out.RabbitCommandPublisher;
import ec.uio.studies.application.DeliveryStore;
import ec.uio.studies.application.RelayDelivery;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Infrastructure-only retries back off; message attempts and leases live in the owned database. */
public final class DeliveryRuntime implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DeliveryRuntime.class);
    private final DeliveryStore store;
    private final RelayDelivery relay;
    private final KafkaFactPublisher facts;
    private final RabbitCommandPublisher commands;
    private final KafkaConsumer<String, String> consumer;
    private final Map<String, Object> connection;
    private final short replication;
    private final int minIsr;
    private final String topic;
    private final String environment;
    private final ConnectionFactory rabbit;
    private boolean kafkaReady;
    private boolean rabbitReady;
    private long nextPoll;
    private int pollFailures;

    public DeliveryRuntime(DeliveryStore store, Map<String, Object> connection, String environment, ConnectionFactory rabbit,
            short replication, int minIsr) {
        if (!environment.matches("[a-z][a-z0-9-]{0,31}")) throw new IllegalArgumentException("Invalid environment");
        this.store = store; this.relay = new RelayDelivery(store); this.connection = Map.copyOf(connection);
        this.replication = replication; this.minIsr = minIsr;
        this.environment = environment; this.rabbit = rabbit;
        topic = "uio." + environment + ".studies.StudyCreated.v1";
        facts = new KafkaFactPublisher(connection, topic);
        commands = new RabbitCommandPublisher(rabbit, "uio." + environment + ".work.v1", "n8n.study-registration.v1");
        var properties = new HashMap<String, Object>(connection);
        properties.putAll(Map.of("group.id", "uio." + environment
                + ".study-registration.v1", "enable.auto.commit", false, "auto.offset.reset", "earliest",
                "max.poll.records", 1, "max.poll.interval.ms", 120000, "default.api.timeout.ms", 5000,
                "request.timeout.ms", 4000, "max.partition.fetch.bytes", 65536));
        consumer = new KafkaConsumer<>(properties, new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(topic));
    }
    @Scheduled(fixedDelayString = "${uio.delivery.poll-ms:1000}")
    public void publishFact() {
        guard(() -> {
            try { ensureTopic(); }
            catch (Exception error) { throw new IllegalStateException("Kafka topic contract unavailable", error); }
            relay.run(DeliveryStore.Stage.FACT, facts);
        });
    }
    /** Verify existing topics too; do not silently accept a downgraded broker topology. */
    public synchronized void ensureTopic() throws Exception {
        if (kafkaReady) return;
        var properties = new HashMap<String, Object>(connection);
        properties.putAll(Map.of("default.api.timeout.ms", 3000, "request.timeout.ms", 2000));
        try (var admin = Admin.create(properties)) {
            try {
                admin.createTopics(List.of(new NewTopic(topic, 3, replication)
                        .configs(Map.of("min.insync.replicas", Integer.toString(minIsr)))))
                        .all().get(4, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException error) {
                if (!(error.getCause() instanceof TopicExistsException)) throw error;
            }
            var description = admin.describeTopics(List.of(topic)).allTopicNames().get(4, java.util.concurrent.TimeUnit.SECONDS).get(topic);
            var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            var config = admin.describeConfigs(List.of(resource)).all().get(4, java.util.concurrent.TimeUnit.SECONDS).get(resource);
            if (description.partitions().size() != 3
                    || description.partitions().stream().anyMatch(partition -> partition.replicas().size() != replication)
                    || !Integer.toString(minIsr).equals(config.get("min.insync.replicas").value())) {
                LOG.error("Kafka topic contract rejected: incompatible partition count, replication or min-ISR");
                throw new IllegalStateException("Incompatible Kafka topic replication or min-ISR");
            }
        }
        kafkaReady = true;
    }
    @Scheduled(fixedDelayString = "${uio.delivery.poll-ms:1000}")
    public void projectInbox() { guard(() -> relay.run(DeliveryStore.Stage.INBOX, null)); }

    @Scheduled(fixedDelayString = "${uio.delivery.poll-ms:1000}")
    public void publishCommand() {
        guard(() -> relay.run(DeliveryStore.Stage.COMMAND, work -> {
            if (!rabbitReady) {
                try (var connection = rabbit.newConnection("ms-02-work-topology"); var channel = connection.createChannel()) {
                    RabbitCommandPublisher.topology(channel, environment);
                }
                rabbitReady = true;
            }
            commands.publish(work);
        }));
    }
    @Scheduled(fixedDelayString = "${uio.delivery.poll-ms:1000}")
    public synchronized void consume() {
        if (System.currentTimeMillis() < nextPoll) return;
        try {
            ensureTopic();
            for (var record : consumer.poll(Duration.ofMillis(200))) {
                var partition = new TopicPartition(record.topic(), record.partition());
                // Never advance the local position past an uncommitted durable outcome.
                consumer.seek(partition, record.offset());
                var id = store.receive(record.topic(), record.partition(), record.offset(), record.key(), record.value());
                relay.run(DeliveryStore.Stage.INBOX, null);
                if (store.settled(id)) {
                    consumer.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)));
                    consumer.seek(partition, record.offset() + 1);
                }
            }
            pollFailures = 0;
        } catch (Exception error) {
            nextPoll = System.currentTimeMillis() + Math.min(60000L, 1000L << Math.min(pollFailures++, 6));
            LOG.warn("Study delivery consumer unavailable: {}", error.getClass().getSimpleName());
        }
    }
    private static void guard(Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) { LOG.warn("Study delivery storage unavailable: {}", error.getClass().getSimpleName()); }
    }
    @Override public synchronized void close() { consumer.close(); facts.close(); }
}
