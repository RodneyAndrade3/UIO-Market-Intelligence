package ec.uio.studies.adapters.in;

import com.rabbitmq.client.ConnectionFactory;
import ec.uio.studies.adapters.out.KafkaFactPublisher;
import ec.uio.studies.adapters.out.RabbitCommandPublisher;
import ec.uio.studies.application.DeliveryStore;
import ec.uio.studies.application.RelayDelivery;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
    private final String bootstrap;
    private final String topic;
    private final String environment;
    private final ConnectionFactory rabbit;
    private boolean kafkaReady;
    private boolean rabbitReady;
    private long nextPoll;
    private int pollFailures;

    public DeliveryRuntime(DeliveryStore store, String bootstrap, String environment, ConnectionFactory rabbit) {
        if (!environment.matches("[a-z][a-z0-9-]{0,31}")) throw new IllegalArgumentException("Invalid environment");
        this.store = store; this.relay = new RelayDelivery(store); this.bootstrap = bootstrap;
        this.environment = environment; this.rabbit = rabbit;
        topic = "uio." + environment + ".studies.StudyCreated.v1";
        facts = new KafkaFactPublisher(bootstrap, topic);
        commands = new RabbitCommandPublisher(rabbit, "uio." + environment + ".work.v1", "n8n.study-registration.v1");
        consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "group.id", "uio." + environment
                + ".study-registration.v1", "enable.auto.commit", false, "auto.offset.reset", "earliest",
                "max.poll.records", 1, "max.poll.interval.ms", 120000, "default.api.timeout.ms", 5000,
                "request.timeout.ms", 4000, "max.partition.fetch.bytes", 65536),
                new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(topic));
    }
    @Scheduled(fixedDelayString = "${uio.delivery.poll-ms:1000}")
    public void publishFact() {
        guard(() -> relay.run(DeliveryStore.Stage.FACT, work -> {
            if (!kafkaReady) {
                try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrap, "default.api.timeout.ms", 3000,
                        "request.timeout.ms", 2000))) {
                    try { admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1))).all().get(4, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (java.util.concurrent.ExecutionException error) {
                        if (!(error.getCause() instanceof TopicExistsException)) throw error;
                    }
                }
                kafkaReady = true;
            }
            facts.publish(work);
        }));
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
        } catch (RuntimeException error) {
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
