package ec.uio.audit.runtime;

import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Only the QA host launcher supplies this read-only bundle. Do not log its contents. */
final class QaSettings {
    static final Path TLS = Path.of("/run/uio-tls");
    final PGSimpleDataSource audit;
    final PGSimpleDataSource suppression;
    final byte[] key;

    static boolean enabled(Map<String, String> env) {
        var target = env.getOrDefault("UIO_ENVIRONMENT", "local");
        var flag = env.getOrDefault("UIO_AUDIT_QA_ENABLED", "false");
        if ("local".equals(target) && "false".equals(flag)) return false;
        if ("qa".equals(target) && "true".equals(flag)) return true;
        throw new IllegalArgumentException("Unsupported audit environment");
    }

    static QaSettings parse(Map<String, String> env, byte[] bytes) {
        try {
            if (!enabled(env)) throw new IllegalArgumentException();
            var mapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
            return new QaSettings(env, mapper.readTree(bytes));
        } catch (RuntimeException invalid) {
            // Never include parser diagnostics or JDBC credentials in service logs.
            throw new IllegalArgumentException("Invalid QA audit settings");
        }
    }

    private QaSettings(Map<String, String> env, JsonNode root) {
        check(root, "spring", "journal", "auditKey");
        var spring = root.get("spring");
        check(spring, "application", "datasource");
        check(spring.get("application"), "name");
        if (!"audit-retention".equals(text(spring.get("application"), "name"))) throw new IllegalArgumentException();
        audit = database(spring.get("datasource"), env, "UIO_DB_HOST", "audit-retention", "audit");
        suppression = database(root.get("journal"), env, "UIO_JOURNAL_DB_HOST", "suppression", "suppression");
        if (audit.getPassword().equals(suppression.getPassword())) throw new IllegalArgumentException();
        var encoded = text(root, "auditKey");
        key = Base64.getDecoder().decode(encoded);
        if (key.length != 32 || !Base64.getEncoder().encodeToString(key).equals(encoded)) {
            throw new IllegalArgumentException();
        }
    }

    private static PGSimpleDataSource database(JsonNode node, Map<String, String> env, String variable,
                                               String instance, String name) {
        check(node, "url", "username", "password");
        var host = env.get(variable);
        var url = "jdbc:postgresql://${" + variable + "}/" + name
                + "_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt";
        var user = "uio_" + name + "_app";
        var password = text(node, "password");
        if (!host.matches("uio-qa-" + instance + "[.][a-z0-9]+[.]us-east-1[.]rds[.]amazonaws[.]com")
                || !text(node, "url").equals(url) || !text(node, "username").equals(user)
                || !password.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException();
        var db = new PGSimpleDataSource();
        db.setUrl(url.replace("${" + variable + "}", host));
        db.setUser(user);
        db.setPassword(password);
        db.setConnectTimeout(4);
        db.setSocketTimeout(8);
        return db;
    }

    private static void check(JsonNode value, String... fields) {
        if (!value.isObject() || !Set.copyOf(value.propertyNames()).equals(Set.of(fields))) {
            throw new IllegalArgumentException();
        }
    }

    private static String text(JsonNode value, String key) {
        if (!value.get(key).isString()) throw new IllegalArgumentException();
        return value.get(key).asString();
    }
}
