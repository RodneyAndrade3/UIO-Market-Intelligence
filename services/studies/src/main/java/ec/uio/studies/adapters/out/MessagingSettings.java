package ec.uio.studies.adapters.out;

import com.rabbitmq.client.ConnectionFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.core.env.Environment;

/** Closed transport contract: isolated local plaintext or authenticated, hostname-verified TLS. */
public final class MessagingSettings {
    private final Map<String, Object> kafka;
    private final ConnectionFactory rabbit;
    private final short replication;
    private final int minIsr;

    private MessagingSettings(Map<String, Object> kafka, ConnectionFactory rabbit, short replication, int minIsr) {
        this.kafka = Map.copyOf(kafka); this.rabbit = rabbit; this.replication = replication; this.minIsr = minIsr;
    }
    public static MessagingSettings from(Environment env) {
        String environment = env.getProperty("uio.environment", "local");
        String profile = env.getProperty("MESSAGING_PROFILE", "local-isolated");
        String stage = env.getProperty("uio.qa-stage", "full");
        if (!stage.equals("full") && !stage.equals("partial")) throw invalid("uio.qa-stage");
        if (stage.equals("partial")) {
            if (!environment.equals("qa") || !profile.equals("qa-partial")
                    || !Boolean.FALSE.equals(env.getProperty("uio.delivery.enabled", Boolean.class))) {
                throw invalid("QA partial stage");
            }
            // Creation still writes its durable outbox. No broker factory or client is constructed.
            return new MessagingSettings(Map.of(), null, (short) 0, 0);
        }
        boolean local = profile.equals("local-isolated");
        boolean isolated = environment.equals("local") || environment.equals("test") || environment.startsWith("test-");
        if (!environment.matches("[a-z][a-z0-9-]{0,31}") || (!local && !profile.equals("mtls"))
                || (local && !environment.equals("local") && !environment.equals("test") && !environment.startsWith("test-"))) {
            throw invalid("MESSAGING_PROFILE");
        }
        if (!local && !env.getProperty("uio.delivery.enabled", Boolean.class, true)) throw invalid("uio.delivery.enabled");
        int rf = number(env, "KAFKA_REPLICATION_FACTOR", local ? 1 : 3);
        int isr = number(env, "KAFKA_MIN_INSYNC_REPLICAS", local ? 1 : 2);
        if (rf < 1 || rf > Short.MAX_VALUE || isr < 1 || isr > rf
                || (!isolated && (rf < 3 || isr < 2))) throw invalid("Kafka quorum");
        if (local && !env.getProperty("uio.delivery.enabled", Boolean.class, true)) {
            return new MessagingSettings(Map.of(), new ConnectionFactory(), (short) rf, isr);
        }
        // QA must not inherit loopback endpoints or a local vhost from application.yaml.
        if (!isolated) {
            for (String name : new String[]{"KAFKA_BOOTSTRAP_SERVERS", "RABBITMQ_HOST", "RABBITMQ_PORT",
                    "RABBITMQ_USER", "RABBITMQ_PASSWORD", "RABBITMQ_VHOST"}) required(env, name);
        }
        var kafka = new HashMap<String, Object>();
        kafka.put("bootstrap.servers", required(env, isolated ? "uio.delivery.kafka-bootstrap" : "KAFKA_BOOTSTRAP_SERVERS"));
        kafka.put("security.protocol", local ? "PLAINTEXT" : "SSL");
        var rabbit = RabbitCommandPublisher.factory(required(env, isolated ? "uio.delivery.rabbit-host" : "RABBITMQ_HOST"),
                number(env, isolated ? "uio.delivery.rabbit-port" : "RABBITMQ_PORT", local ? 5672 : 5671),
                required(env, isolated ? "uio.delivery.rabbit-user" : "RABBITMQ_USER"),
                required(env, isolated ? "uio.delivery.rabbit-password" : "RABBITMQ_PASSWORD"),
                required(env, isolated ? "uio.delivery.rabbit-vhost" : "RABBITMQ_VHOST"));
        if (rabbit.getPort() < 1 || rabbit.getPort() > 65535) throw invalid("uio.delivery.rabbit-port");
        if (!local) {
            for (String broker : new String[]{"KAFKA", "RABBITMQ"}) {
                // Validate stores and passwords at startup, before any durable work is claimed.
                KeyStore trust = load(env, broker + "_TLS_TRUSTSTORE");
                KeyStore key = load(env, broker + "_TLS_KEYSTORE");
                if (broker.equals("KAFKA")) {
                    kafka.put("ssl.endpoint.identification.algorithm", "https");
                    kafka.put("ssl.enabled.protocols", "TLSv1.3,TLSv1.2");
                    kafka.put("ssl.truststore.type", "PKCS12"); kafka.put("ssl.keystore.type", "PKCS12");
                    kafka.put("ssl.truststore.location", required(env, broker + "_TLS_TRUSTSTORE"));
                    kafka.put("ssl.truststore.password", required(env, broker + "_TLS_TRUSTSTORE_PASSWORD"));
                    kafka.put("ssl.keystore.location", required(env, broker + "_TLS_KEYSTORE"));
                    kafka.put("ssl.keystore.password", required(env, broker + "_TLS_KEYSTORE_PASSWORD"));
                    kafka.put("ssl.key.password", required(env, broker + "_TLS_KEYSTORE_PASSWORD"));
                } else {
                    try {
                        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
                        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                        km.init(key, required(env, broker + "_TLS_KEYSTORE_PASSWORD").toCharArray());
                        var context = SSLContext.getInstance("TLS"); context.init(km.getKeyManagers(), tm.getTrustManagers(), null);
                        rabbit.useSslProtocol(context); rabbit.enableHostnameVerification();
                    } catch (java.security.GeneralSecurityException error) { throw invalid("RabbitMQ TLS stores"); }
                }
            }
        }
        return new MessagingSettings(kafka, rabbit, (short) rf, isr);
    }
    private static KeyStore load(Environment env, String prefix) {
        try (var input = Files.newInputStream(Path.of(required(env, prefix)))) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(input, required(env, prefix + "_PASSWORD").toCharArray());
            boolean entry = false;
            for (var aliases = store.aliases(); aliases.hasMoreElements();) {
                String alias = aliases.nextElement();
                if (prefix.endsWith("KEYSTORE") && store.isKeyEntry(alias)) {
                    store.getKey(alias, required(env, prefix + "_PASSWORD").toCharArray());
                    for (var certificate : store.getCertificateChain(alias)) {
                        ((java.security.cert.X509Certificate) certificate).checkValidity();
                    }
                    entry = true;
                } else if (prefix.endsWith("TRUSTSTORE") && store.isCertificateEntry(alias)) entry = true;
            }
            if (!entry) throw invalid(prefix);
            return store;
        } catch (java.io.IOException | java.security.GeneralSecurityException | java.nio.file.InvalidPathException error) {
            throw invalid(prefix);
        }
    }
    private static String required(Environment env, String name) {
        String value = env.getProperty(name);
        if (value == null || value.isBlank()) throw invalid(name);
        return value;
    }
    private static int number(Environment env, String name, int fallback) {
        try { return Integer.parseInt(env.getProperty(name, Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw invalid(name); }
    }
    private static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid messaging configuration: " + name);
    }
    public Map<String, Object> kafka() { return kafka; }
    public ConnectionFactory rabbit() { return rabbit; }
    public short replication() { return replication; }
    public int minIsr() { return minIsr; }
}
