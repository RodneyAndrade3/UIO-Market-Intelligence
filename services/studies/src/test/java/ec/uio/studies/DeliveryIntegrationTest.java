package ec.uio.studies;

import com.rabbitmq.client.ConnectionFactory;
import ec.uio.studies.adapters.in.DeliveryRuntime;
import ec.uio.studies.adapters.out.JdbcDeliveryStore;
import ec.uio.studies.adapters.out.JdbcStudyStore;
import ec.uio.studies.adapters.out.KafkaFactPublisher;
import ec.uio.studies.adapters.out.RabbitCommandPublisher;
import ec.uio.studies.adapters.out.SyntheticScopeCatalog;
import ec.uio.studies.application.CreateStudy;
import ec.uio.studies.application.DeliveryStore;
import ec.uio.studies.application.RelayDelivery;
import ec.uio.studies.domain.StudyCommand;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("delivery")
class DeliveryIntegrationTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private JdbcDeliveryStore store;
    private CreateStudy studies;
    private String environment;
    private String topic;
    private ConnectionFactory rabbit;
    private final JsonMapper json = new JsonMapper();

    @BeforeEach void prepare() throws Exception {
        var source = new DriverManagerDataSource(required("DELIVERY_DB_URL"), required("TEST_DB_USER"), required("TEST_DB_PASSWORD"));
        jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).startsWith("uio_delivery_test_");
        Flyway.configure().dataSource(source).load().migrate();
        jdbc.execute("TRUNCATE studies.notification_command, studies.event_receipt, studies.event_inbox, "
                + "studies.outbox, studies.idempotency_receipt, studies.study CASCADE");
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        environment = "test-" + UUID.randomUUID().toString().substring(0, 8);
        topic = "uio." + environment + ".studies.StudyCreated.v1";
        store = freshStore();
        studies = new CreateStudy(new SyntheticScopeCatalog(), new JdbcStudyStore(jdbc, tx, environment));
        rabbit = DeliveryTestConnections.settings().rabbit();
        try (var admin = Admin.create(DeliveryTestConnections.settings().kafka())) {
            admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1))).all().get(15, TimeUnit.SECONDS);
        }
        topology();
    }
    @Test void rollbackAndUncommittedStudyNeverReachKafka() throws Exception {
        try (var publisher = publisher(); var consumer = consumer()) {
            tx.executeWithoutResult(status -> {
                create();
                // A relay invoked inside the caller's transaction must still read only committed facts.
                assertThat(new RelayDelivery(freshStore()).run(DeliveryStore.Stage.FACT, publisher)).isFalse();
                status.setRollbackOnly();
            });
            assertThat(count("study")).isZero();
            assertThat(count("outbox")).isZero();
            assertThat(consumer.poll(Duration.ofSeconds(3))).isEmpty();
            create();
            assertThat(new RelayDelivery(store).run(DeliveryStore.Stage.FACT, publisher)).isTrue();
            assertThat(records(consumer, 1)).hasSize(1);
            assertThat(state("outbox")).isEqualTo("DELIVERED");
        }
    }
    @Test void lostKafkaConfirmationAndOffsetReplayCreateOneLogicalCommand() throws Exception {
        create();
        try (var publisher = publisher(); var consumer = consumer()) {
            var relay = new RelayDelivery(store);
            relay.run(DeliveryStore.Stage.FACT, work -> { publisher.publish(work); throw new IOException("lost confirmation"); });
            assertThat(jdbc.queryForObject("SELECT published_at FROM studies.outbox", Object.class)).isNull();
            due("outbox");
            new RelayDelivery(freshStore()).run(DeliveryStore.Stage.FACT, publisher);
            var bodies = records(consumer, 2);
            assertThat(bodies).hasSize(2);
            assertThat(bodies.get(0)).isEqualTo(bodies.get(1));
            var event = json.readTree(bodies.getFirst());
            for (int i = 0; i < 2; i++) store.receive(topic, 0, i, event.get("aggregateId").asString(), bodies.get(i));
            relay.run(DeliveryStore.Stage.INBOX, null);
            new RelayDelivery(freshStore()).run(DeliveryStore.Stage.INBOX, null);
            // Simulates lost offset commit: the same Kafka record is received again after restart.
            UUID replay = store.receive(topic, 0, 0, event.get("aggregateId").asString(), bodies.getFirst());
            assertThat(store.settled(replay)).isTrue();
            assertThat(count("event_receipt")).isEqualTo(1);
            assertThat(count("notification_command")).isEqualTo(1);
            assertThat(command().get("eventId")).isEqualTo(event.get("eventId"));
            assertThat(command().get("correlationId")).isEqualTo(event.get("correlationId"));
            assertThat(command().get("environment")).isEqualTo(event.get("environment"));
        }
    }
    @Test void receiptAndCommandRollbackTogetherAndInboxRecovers() {
        enqueue();
        jdbc.execute("CREATE FUNCTION studies.reject_command() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc.execute("CREATE TRIGGER reject_command BEFORE INSERT ON studies.notification_command FOR EACH ROW EXECUTE FUNCTION studies.reject_command()");
        try {
            new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
            assertThat(count("event_receipt")).isZero();
            assertThat(count("notification_command")).isZero();
            assertThat(state("event_inbox")).isEqualTo("PENDING");
        } finally {
            jdbc.execute("DROP TRIGGER reject_command ON studies.notification_command");
            jdbc.execute("DROP FUNCTION studies.reject_command()");
        }
        due("event_inbox");
        new RelayDelivery(freshStore()).run(DeliveryStore.Stage.INBOX, null);
        assertThat(count("event_receipt")).isEqualTo(1);
        assertThat(count("notification_command")).isEqualTo(1);
    }
    @Test void concurrentWorkersAndDuplicateEventsKeepOneReceiptAndCommand() throws Exception {
        String body = enqueue();
        String key = json.readTree(body).get("aggregateId").asString();
        for (int i = 1; i < 16; i++) store.receive(topic, 0, i, key, body);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> {
                start.await();
                var relay = new RelayDelivery(freshStore());
                for (int j = 0; j < 16; j++) relay.run(DeliveryStore.Stage.INBOX, null);
                return null;
            }));
            start.countDown();
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        }
        assertThat(count("notification_command")).isEqualTo(1);
        assertThat(count("event_receipt")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM studies.event_inbox WHERE delivery_state='DELIVERED'", Integer.class)).isEqualTo(16);
    }
    @Test void lostRabbitConfirmationMayRepeatPhysicalMessageButPreservesCommand() throws Exception {
        enqueue(); new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
        UUID id = jdbc.queryForObject("SELECT command_id FROM studies.notification_command", UUID.class);
        var publisher = rabbitPublisher("n8n.study-registration.v1");
        new RelayDelivery(store).run(DeliveryStore.Stage.COMMAND, work -> { publisher.publish(work); throw new IOException("lost confirmation"); });
        assertThat(jdbc.queryForObject("SELECT dispatched_at FROM studies.notification_command", Object.class)).isNull();
        due("notification_command");
        new RelayDelivery(freshStore()).run(DeliveryStore.Stage.COMMAND, publisher);
        try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
            for (int i = 0; i < 2; i++) {
                var message = channel.basicGet(queue(), false);
                assertThat(message).isNotNull();
                assertThat(message.getProps().getMessageId()).isEqualTo(id.toString());
                assertThat(message.getProps().getDeliveryMode()).isEqualTo(2);
                assertThat(json.readTree(new String(message.getBody(), StandardCharsets.UTF_8))).isEqualTo(command());
                channel.basicAck(message.getEnvelope().getDeliveryTag(), false);
            }
            assertThat(channel.basicGet(queue(), true)).isNull();
        }
        assertThat(count("notification_command")).isEqualTo(1);
        assertThat(state("notification_command")).isEqualTo("DELIVERED");
    }
    @Test void unroutableWorkExhaustsBudgetAndExplicitRecoveryKeepsIdentity() throws Exception {
        enqueue(); new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
        var original = command();
        var relay = new RelayDelivery(store);
        for (int attempt = 1; attempt <= 3; attempt++) {
            relay.run(DeliveryStore.Stage.COMMAND, rabbitPublisher("unbound.route"));
            assertThat(jdbc.queryForObject("SELECT attempts FROM studies.notification_command", Integer.class)).isEqualTo(attempt);
            if (attempt < 3) {
                assertThat(relay.run(DeliveryStore.Stage.COMMAND, rabbitPublisher("unbound.route"))).isFalse();
                due("notification_command");
            }
        }
        assertThat(state("notification_command")).isEqualTo("FAILED");
        assertThat(relay.run(DeliveryStore.Stage.COMMAND, rabbitPublisher("unbound.route"))).isFalse();
        assertThat(jdbc.queryForObject("SELECT dispatched_at FROM studies.notification_command", Object.class)).isNull();
        jdbc.update("UPDATE studies.notification_command SET delivery_state='PENDING',attempts=0,next_attempt_at=now(),lease_token=NULL WHERE delivery_state='FAILED'");
        new RelayDelivery(freshStore()).run(DeliveryStore.Stage.COMMAND, rabbitPublisher("n8n.study-registration.v1"));
        assertThat(command()).isEqualTo(original);
        assertThat(state("notification_command")).isEqualTo("DELIVERED");
    }
    @Test void unacknowledgedRabbitDeliveryReturnsAndRejectedWorkReachesDurableFailedQueue() throws Exception {
        enqueue(); new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
        new RelayDelivery(store).run(DeliveryStore.Stage.COMMAND, rabbitPublisher("n8n.study-registration.v1"));
        var original = command();
        try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
            assertThat(channel.basicGet(queue(), false)).isNotNull();
            // Closing without acknowledgement forces broker redelivery to the SCRUM-24 consumer.
        }
        try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
            var message = channel.basicGet(queue(), false);
            assertThat(message).isNotNull();
            assertThat(message.getEnvelope().isRedeliver()).isTrue();
            assertThat(message.getProps().getMessageId()).isEqualTo(original.get("commandId").asString());
            channel.basicReject(message.getEnvelope().getDeliveryTag(), false);
            await(() -> channel.queueDeclarePassive(queue() + ".failed").getMessageCount() == 1);
            var failed = channel.basicGet(queue() + ".failed", true);
            assertThat(json.readTree(new String(failed.getBody(), StandardCharsets.UTF_8))).isEqualTo(original);
            assertThat(failed.getProps().getDeliveryMode()).isEqualTo(2);
        }
    }
    @Test void expiredLeaseFencesOldWorkerAndLastCrashedAttemptFails() {
        create();
        var old = store.claim(DeliveryStore.Stage.FACT).orElseThrow();
        assertThat(store.claim(DeliveryStore.Stage.FACT)).isEmpty();
        jdbc.update("UPDATE studies.outbox SET lease_until=now()-interval '1 second'");
        var current = freshStore().claim(DeliveryStore.Stage.FACT).orElseThrow();
        assertThat(current.id()).isEqualTo(old.id());
        assertThat(current.body()).isEqualTo(old.body());
        store.complete(DeliveryStore.Stage.FACT, old);
        assertThat(state("outbox")).isEqualTo("IN_FLIGHT");
        jdbc.update("UPDATE studies.outbox SET attempts=3,lease_until=now()-interval '1 second'");
        assertThat(freshStore().claim(DeliveryStore.Stage.FACT)).isEmpty();
        assertThat(state("outbox")).isEqualTo("FAILED");
        store.complete(DeliveryStore.Stage.FACT, current);
        assertThat(jdbc.queryForObject("SELECT published_at FROM studies.outbox", Object.class)).isNull();
    }
    @Test void poisonWrongEnvironmentAndConflictingEventAreQuarantinedWithoutNewCommands() {
        String body = enqueue();
        new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
        String key = json.readTree(body).get("aggregateId").asString();
        store.receive(topic, 0, 1, key, "{broken");
        store.receive(topic, 0, 2, key, body.replace(environment, "other-environment"));
        store.receive(topic, 0, 3, key, body.replace("Coffee shop", "Different idea"));
        for (int i = 0; i < 12; i++) {
            due("event_inbox");
            new RelayDelivery(store).run(DeliveryStore.Stage.INBOX, null);
        }
        assertThat(count("notification_command")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM studies.event_inbox WHERE delivery_state='FAILED'", Integer.class)).isEqualTo(3);
    }
    @Test void unavailableBrokersRecoverWithStableIdsAndPersistQueueAcrossRestart() throws Exception {
        create();
        String kafkaContainer = required("DELIVERY_KAFKA_CONTAINER");
        docker("stop", "--time", "5", kafkaContainer);
        try (var publisher = publisher()) {
            new RelayDelivery(store).run(DeliveryStore.Stage.FACT, publisher);
            assertThat(state("outbox")).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT published_at FROM studies.outbox", Object.class)).isNull();
        } finally { docker("start", kafkaContainer); }
        await(() -> {
            var config = new HashMap<String, Object>(DeliveryTestConnections.settings().kafka());
            config.putAll(Map.of("default.api.timeout.ms", 3000, "request.timeout.ms", 2000));
            try (var admin = Admin.create(config)) {
                return !admin.describeCluster().nodes().get(4, TimeUnit.SECONDS).isEmpty();
            } catch (Exception error) { return false; }
        });
        due("outbox");
        try (var publisher = publisher()) { new RelayDelivery(freshStore()).run(DeliveryStore.Stage.FACT, publisher); }
        assertThat(state("outbox")).isEqualTo("DELIVERED");
        // Poll and commit only after the local inbox projection transaction commits.
        try (var runtime = new DeliveryRuntime(store, DeliveryTestConnections.settings().kafka(), environment, rabbit, (short) 1, 1)) {
            await(() -> { runtime.consume(); return count("notification_command") == 1; });
        }
        var original = command();
        String rabbitContainer = required("DELIVERY_RABBIT_CONTAINER");
        docker("stop", "--time", "5", rabbitContainer);
        try {
            new RelayDelivery(store).run(DeliveryStore.Stage.COMMAND, rabbitPublisher("n8n.study-registration.v1"));
            assertThat(state("notification_command")).isEqualTo("PENDING");
        } finally { docker("start", rabbitContainer); }
        await(() -> {
            try { topology(); return true; } catch (Exception error) { return false; }
        });
        due("notification_command");
        new RelayDelivery(freshStore()).run(DeliveryStore.Stage.COMMAND, rabbitPublisher("n8n.study-registration.v1"));
        assertThat(state("notification_command")).isEqualTo("DELIVERED");
        docker("restart", "--time", "5", rabbitContainer);
        await(() -> {
            try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
                return channel.queueDeclarePassive(queue()).getMessageCount() == 1;
            } catch (Exception error) { return false; }
        });
        try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
            var message = channel.basicGet(queue(), true);
            assertThat(json.readTree(new String(message.getBody(), StandardCharsets.UTF_8))).isEqualTo(original);
        }
    }
    @Test void actualServiceProcessRestartRecoversPendingOutboxAndInbox() throws Exception {
        create();
        Process first = startService();
        try { await(() -> "DELIVERED".equals(state("outbox")) && count("notification_command") == 1); }
        finally { first.destroyForcibly().waitFor(20, TimeUnit.SECONDS); }
        var original = command();
        // Replay a durable pending inbox after process death; the event receipt remains authoritative.
        jdbc.update("UPDATE studies.event_inbox SET delivery_state='PENDING',next_attempt_at=now(),lease_token=NULL");
        create();
        Process second = startService();
        try {
            await(() -> jdbc.queryForObject("SELECT count(*) FROM studies.notification_command WHERE delivery_state='DELIVERED'", Integer.class) == 2);
            assertThat(count("notification_command")).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT body::text FROM studies.notification_command WHERE command_id=?", String.class,
                    UUID.fromString(original.get("commandId").asString()))).isNotNull();
        } finally { second.destroyForcibly().waitFor(20, TimeUnit.SECONDS); }
    }

    private Process startService() throws IOException {
        Path tls = Path.of(required("DELIVERY_TLS_DIR"));
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", "build/libs/studies.jar");
        builder.environment().put("UIO_DELIVERY_ENABLED", "true");
        builder.environment().putAll(Map.of("DB_URL", required("DELIVERY_DB_URL"), "DB_USER", required("TEST_DB_USER"),
                "DB_PASSWORD", required("TEST_DB_PASSWORD"), "UIO_ENVIRONMENT", environment,
                "SERVICE_CERTIFICATE", tls.resolve("studies.crt").toString(), "SERVICE_PRIVATE_KEY", tls.resolve("studies.key").toString(),
                "SERVICE_TRUST_CERTIFICATE", tls.resolve("ca.crt").toString(), "STUDIES_GRPC_PORT", "0", "SERVER_PORT", "0"));
        builder.environment().putAll(Map.of("KAFKA_BOOTSTRAP_SERVERS", required("DELIVERY_KAFKA"),
                "RABBITMQ_HOST", "localhost", "RABBITMQ_PORT", required("DELIVERY_RABBIT_PORT"),
                "RABBITMQ_USER", required("DELIVERY_RABBIT_USER"), "RABBITMQ_PASSWORD", required("DELIVERY_RABBIT_PASSWORD"),
                "RABBITMQ_VHOST", "uio-test", "UIO_DELIVERY_POLL_MS", "100"));
        return builder.redirectErrorStream(true).redirectOutput(Path.of(required("DELIVERY_LOG_DIR"),
                "service-" + UUID.randomUUID() + ".log").toFile()).start();
    }
    private String enqueue() {
        create();
        var fact = store.claim(DeliveryStore.Stage.FACT).orElseThrow();
        store.complete(DeliveryStore.Stage.FACT, fact);
        store.receive(topic, 0, 0, json.readTree(fact.body()).get("aggregateId").asString(), fact.body());
        return fact.body();
    }
    private void create() { studies.create(new StudyCommand(UUID.randomUUID(), UUID.randomUUID().toString(),
            "Coffee shop", "Assess competition", "synthetic:quito-pilot", 1, "", UUID.randomUUID())); }
    private JdbcDeliveryStore freshStore() { return new JdbcDeliveryStore(jdbc, tx, environment, 3, Duration.ofSeconds(2), Duration.ofSeconds(30)); }
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM studies." + table, Integer.class); }
    private String state(String table) { return jdbc.queryForObject("SELECT delivery_state FROM studies." + table, String.class); }
    private void due(String table) { jdbc.update("UPDATE studies." + table + " SET next_attempt_at=now()-interval '1 second'"); }
    private tools.jackson.databind.JsonNode command() {
        return json.readTree(jdbc.queryForObject("SELECT body::text FROM studies.notification_command", String.class));
    }
    private KafkaFactPublisher publisher() { return new KafkaFactPublisher(DeliveryTestConnections.settings().kafka(), topic); }
    private RabbitCommandPublisher rabbitPublisher(String route) { return new RabbitCommandPublisher(rabbit, "uio." + environment + ".work.v1", route); }
    private String queue() { return "uio." + environment + ".n8n.study-registration.v1"; }
    private void topology() throws Exception {
        try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) { RabbitCommandPublisher.topology(channel, environment); }
    }
    private KafkaConsumer<String, String> consumer() {
        var config = new HashMap<String, Object>(DeliveryTestConnections.settings().kafka());
        config.putAll(Map.of("group.id", UUID.randomUUID().toString(), "auto.offset.reset", "earliest", "enable.auto.commit", false));
        var consumer = new KafkaConsumer<String, String>(config,
                new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(topic)); return consumer;
    }
    private static List<String> records(KafkaConsumer<String, String> consumer, int expected) throws Exception {
        var result = new ArrayList<String>();
        await(() -> { consumer.poll(Duration.ofMillis(200)).forEach(record -> result.add(record.value())); return result.size() >= expected; });
        return result;
    }
    private static String required(String name) { return java.util.Objects.requireNonNull(System.getenv(name), name); }
    private static void docker(String... arguments) throws Exception {
        var command = new ArrayList<String>(); command.add("docker"); command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
    }
    private static void await(java.util.concurrent.Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) { if (condition.call()) return; Thread.sleep(200); }
        throw new AssertionError("Timed out waiting for durable outcome");
    }
}
