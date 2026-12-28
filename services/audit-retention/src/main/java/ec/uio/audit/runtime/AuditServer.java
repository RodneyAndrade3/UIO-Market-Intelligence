package ec.uio.audit.runtime;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;

@SpringBootConfiguration(proxyBeanMethods = false)
public class AuditServer {
    public static void main(String[] args) throws Exception {
        if (Arrays.equals(args, new String[]{"--provision"})) {
            stores(true);
            return;
        }
        if (args.length != 0) throw new IllegalArgumentException("Unsupported command");
        var app = new SpringApplication(AuditServer.class);
        app.setBannerMode(Banner.Mode.OFF);
        app.setWebApplicationType(WebApplicationType.NONE);
        try (var context = app.run()) {
            var server = context.getBean(Server.class);
            System.out.println("MS-10 ready on loopback port " + server.getPort());
            server.awaitTermination();
        }
    }

    @Bean(destroyMethod = "shutdownNow")
    Server server() throws Exception {
        var stores = stores(false);
        var tls = Path.of(required("UIO_AUDIT_TLS_DIR"));
        int port = Integer.parseInt(required("UIO_AUDIT_PORT"));
        var credentials = TlsServerCredentials.newBuilder()
                .keyManager(tls.resolve("audit.crt").toFile(), tls.resolve("audit.key").toFile())
                .trustManager(tls.resolve("ca.crt").toFile())
                .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build();
        return io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forAddress(
                        new InetSocketAddress("127.0.0.1", port), credentials)
                .maxInboundMessageSize(8192).maxConcurrentCallsPerConnection(16)
                .handshakeTimeout(5, TimeUnit.SECONDS)
                .addService(ServerInterceptors.intercept(new AuditRpc(stores[0], stores[1]), new Workload()))
                .build().start();
    }

    static Journal[] stores(boolean provision) throws Exception {
        byte[] secret = Files.readAllBytes(Path.of(required("UIO_AUDIT_KEY_FILE")));
        try {
            return new Journal[] {
                open("UIO_AUDIT", "retention_db", Journal.Stream.AUDIT, secret, provision),
                open("UIO_JOURNAL", "suppression_db", Journal.Stream.SUPPRESSION, secret, provision)
            };
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static Journal open(String prefix, String name, Journal.Stream stream, byte[] secret,
                                boolean provision) throws Exception {
        var db = database(prefix, name);
        var journal = new Journal(stream, db, secret, Clock.systemUTC());
        if (provision) {
            Flyway.configure().dataSource(db).cleanDisabled(true).load().migrate();
            journal.provision();
        }
        journal.execute((view, at) -> null);
        return journal;
    }

    static PGSimpleDataSource database(String prefix, String name) {
        var url = required(prefix + "_DB_URL");
        if (!url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/" + name)) {
            throw new IllegalArgumentException("Only isolated local databases are supported");
        }
        var db = new PGSimpleDataSource();
        db.setUrl(url);
        db.setUser(required(prefix + "_DB_USER"));
        db.setPassword(required(prefix + "_DB_PASSWORD"));
        db.setConnectTimeout(4);
        db.setSocketTimeout(8);
        return db;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }
}
