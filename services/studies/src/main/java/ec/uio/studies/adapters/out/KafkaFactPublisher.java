package ec.uio.studies.adapters.out;

import ec.uio.studies.application.ConfirmedPublisher;
import ec.uio.studies.application.DeliveryStore.Work;
import java.time.Duration;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import tools.jackson.databind.json.JsonMapper;

public final class KafkaFactPublisher implements ConfirmedPublisher, AutoCloseable {
    private final KafkaProducer<String, String> producer;
    private final String topic;
    public KafkaFactPublisher(Map<String, Object> connection, String topic) {
        this.topic = topic;
        var properties = new HashMap<String, Object>(connection);
        properties.putAll(Map.of("acks", "all",
                "enable.idempotence", true, "max.block.ms", 3000, "delivery.timeout.ms", 5000,
                "request.timeout.ms", 3000, "linger.ms", 0));
        producer = new KafkaProducer<>(properties, new StringSerializer(), new StringSerializer());
    }
    @Override public void publish(Work work) throws Exception {
        var event = new JsonMapper().readTree(work.body());
        var record = new ProducerRecord<>(topic, event.get("aggregateId").asString(), work.body());
        producer.send(record).get(8, TimeUnit.SECONDS);
    }
    @Override public void close() { producer.close(Duration.ofSeconds(3)); }
}
