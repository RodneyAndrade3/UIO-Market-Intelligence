package ec.uio.studies.adapters.out;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import ec.uio.studies.application.ConfirmedPublisher;
import ec.uio.studies.application.DeliveryStore.Work;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;

public final class RabbitCommandPublisher implements ConfirmedPublisher {
    private final ConnectionFactory factory;
    private final String exchange;
    private final String route;
    public RabbitCommandPublisher(ConnectionFactory factory, String exchange, String route) {
        this.factory = factory; this.exchange = exchange; this.route = route;
    }
    public static ConnectionFactory factory(String host, int port, String user, String password, String vhost) {
        var factory = new ConnectionFactory();
        factory.setHost(host); factory.setPort(port); factory.setUsername(user); factory.setPassword(password);
        factory.setVirtualHost(vhost); factory.setConnectionTimeout(3000); factory.setHandshakeTimeout(3000);
        factory.setChannelRpcTimeout(3000); factory.setAutomaticRecoveryEnabled(false);
        return factory;
    }
    public static void topology(com.rabbitmq.client.Channel channel, String environment) throws Exception {
        String exchange = "uio." + environment + ".work.v1";
        String queue = "uio." + environment + ".n8n.study-registration.v1";
        channel.exchangeDeclare(exchange, "direct", true);
        channel.exchangeDeclare(exchange + ".failed", "direct", true);
        channel.queueDeclare(queue + ".failed", true, false, false, Map.of("x-queue-type", "quorum"));
        channel.queueBind(queue + ".failed", exchange + ".failed", "study-registration.failed");
        channel.queueDeclare(queue, true, false, false, Map.of("x-queue-type", "quorum", "x-delivery-limit", 5,
                "x-dead-letter-exchange", exchange + ".failed", "x-dead-letter-routing-key", "study-registration.failed",
                "x-dead-letter-strategy", "at-least-once", "x-overflow", "reject-publish"));
        channel.queueBind(queue, exchange, "n8n.study-registration.v1");
    }
    @Override public void publish(Work work) throws Exception {
        // A separate bounded channel per attempt avoids confirms from a prior uncertain publication.
        try (var connection = factory.newConnection("ms-02-study-registration"); var channel = connection.createChannel()) {
            channel.confirmSelect();
            var returned = new AtomicBoolean();
            channel.addReturnListener(message -> returned.set(true));
            var body = new JsonMapper().readTree(work.body());
            var properties = new AMQP.BasicProperties.Builder().deliveryMode(2).contentType("application/json")
                    .messageId(work.id().toString()).correlationId(body.get("correlationId").asString())
                    .type("NotifyStudyRegistered.v1").headers(Map.of("environment", body.get("environment").asString(),
                            "schemaVersion", 1, "eventId", body.get("eventId").asString())).build();
            channel.basicPublish(exchange, route, true, properties, work.body().getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5000);
            // RabbitMQ sends basic.return before the corresponding basic.ack on this channel.
            if (returned.get()) throw new IllegalStateException("UnroutableCommand");
        }
    }
}
