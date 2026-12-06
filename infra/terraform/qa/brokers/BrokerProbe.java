import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.acl.*;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.resource.*;

/** Synthetic local probe; no deployment credentials or application data. */
public class BrokerProbe {
    static final String TOPIC = "uio.qa.studies.StudyCreated.v1";
    static final String GROUP = "uio.qa.study-registration.v1";
    public static void main(String[] args) throws Exception {
        var p = new Properties();
        try (var input = Files.newInputStream(Path.of(args[1]))) { p.load(input); }
        p.put("bootstrap.servers", args[2]);
        p.put("request.timeout.ms", "5000"); p.put("default.api.timeout.ms", "10000");
        try {
            switch (args[0]) {
            case "snapshot":
                try (var admin = Admin.create(p)) {
                    var topic = admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC);
                    var offsets = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get();
                    var latest = new java.util.HashMap<org.apache.kafka.common.TopicPartition, OffsetSpec>();
                    for (var part : topic.partitions())
                        latest.put(new org.apache.kafka.common.TopicPartition(TOPIC, part.partition()), OffsetSpec.latest());
                    var ends = admin.listOffsets(latest).all().get();
                    var rows = new java.util.ArrayList<String>();
                    for (var part : topic.partitions()) {
                        var tp = new org.apache.kafka.common.TopicPartition(TOPIC, part.partition());
                        var committed = offsets.get(tp);
                        rows.add("[" + part.partition() + "," + (committed == null ? "null" : committed.offset())
                            + "," + ends.get(tp).offset() + "]");
                    }
                    System.out.println("SNAPSHOT:{\"clusterId\":\"" + admin.describeCluster().clusterId().get()
                        + "\",\"topicId\":\"" + topic.topicId() + "\",\"partitions\":[" + String.join(",", rows) + "]}");
                }
                break;
            case "bootstrap":
                try (var admin = Admin.create(p)) {
                    if (!admin.listTopics().names().get().contains(TOPIC))
                        admin.createTopics(List.of(new NewTopic(TOPIC, 3, (short)3)
                            .configs(Map.of("min.insync.replicas", "2")))).all().get();
                    var topic = admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC);
                    if (topic.partitions().size()!=3 || topic.partitions().stream().anyMatch(x -> x.replicas().size()!=3 || x.isr().size()!=3))
                        throw new IllegalStateException("Topic replication mismatch");
                    var resource = new ConfigResource(ConfigResource.Type.TOPIC, TOPIC);
                    if (!admin.describeConfigs(List.of(resource)).all().get().get(resource).get("min.insync.replicas").value().equals("2"))
                        throw new IllegalStateException("Topic ISR mismatch");
                    var bindings = new java.util.ArrayList<AclBinding>();
                    for (var op : List.of(AclOperation.CREATE, AclOperation.DESCRIBE, AclOperation.DESCRIBE_CONFIGS, AclOperation.WRITE, AclOperation.READ))
                        bindings.add(new AclBinding(new ResourcePattern(ResourceType.TOPIC, TOPIC, PatternType.LITERAL),
                            new AccessControlEntry("User:uio-qa-studies", "*", op, AclPermissionType.ALLOW)));
                    bindings.add(new AclBinding(new ResourcePattern(ResourceType.GROUP, GROUP, PatternType.LITERAL),
                        new AccessControlEntry("User:uio-qa-studies", "*", AclOperation.READ, AclPermissionType.ALLOW)));
                    admin.createAcls(bindings).all().get();
                }
                break;
            case "produce":
                p.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
                p.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
                p.put("acks", "all"); p.put("enable.idempotence", "true");
                p.put("delivery.timeout.ms", "15000"); p.put("max.block.ms", "10000");
                try (var producer = new KafkaProducer<String,String>(p)) {
                    producer.send(new ProducerRecord<>(TOPIC, 0, "synthetic-study", args[3])).get();
                }
                break;
            case "consume":
                p.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
                p.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
                p.put("group.id", GROUP); p.put("enable.auto.commit", "false"); p.put("auto.offset.reset", "earliest");
                try (var consumer = new KafkaConsumer<String,String>(p)) {
                    consumer.subscribe(List.of(TOPIC));
                    int count=0; long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
                    while (System.nanoTime()<deadline) {
                        var records=consumer.poll(Duration.ofSeconds(1));
                        for (var record : records) {
                            if (!"synthetic-study".equals(record.key())) throw new IllegalStateException("Original key lost");
                            System.out.println(record.value()); count++;
                        }
                        if (Integer.parseInt(args[3])>0 && count>=Integer.parseInt(args[3])) break;
                    }
                    if (count!=Integer.parseInt(args[3])) throw new IllegalStateException("Unexpected record count");
                    consumer.commitSync();
                }
                break;
            case "denied":
                try (var admin = Admin.create(p)) { admin.describeTopics(List.of(TOPIC)).allTopicNames().get(); }
                break;
            default: throw new IllegalArgumentException();
            }
            System.out.println("PROBE_OK");
        } catch (Exception e) {
            // No connection/configuration dumps or credentials in evidence.
            System.err.println("PROBE_REJECTED " + e.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
