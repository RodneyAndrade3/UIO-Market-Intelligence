package ec.uio.reports;

import ec.uio.reports.application.ReportStore;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootApplication
public class ReportsApplication {
    public static void main(String[] args) throws InterruptedException {
        SpringApplication.run(ReportsApplication.class, args).getBean(Server.class).awaitTermination();
    }

    private static String env(String name) {
        String value = System.getenv("UIO_REPORTS_" + name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing configuration " + name);
        return value;
    }

    static ManagedChannel channel(Path tls, String client, String host, int port) throws IOException {
        var context = GrpcSslContexts.forClient().trustManager(tls.resolve("ca.crt").toFile())
                .keyManager(tls.resolve(client + ".crt").toFile(), tls.resolve(client + ".key").toFile()).build();
        return NettyChannelBuilder.forAddress(host, port).sslContext(context).disableRetry().build();
    }

    static Server server(Path tls, String name, int port, String allowed, BindableService rpc) throws IOException {
        var context = GrpcSslContexts.forServer(tls.resolve(name + ".crt").toFile(), tls.resolve(name + ".key").toFile())
                .trustManager(tls.resolve("ca.crt").toFile()).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port).sslContext(context).maxInboundMessageSize(512 * 1024)
                .addService(ServerInterceptors.intercept(rpc, new WorkloadIdentity(allowed))).build().start();
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel studiesChannel() throws IOException {
        return channel(Path.of(env("TLS_DIR")), "reports", env("STUDIES_HOST"), Integer.parseInt(env("STUDIES_PORT")));
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel analysisChannel() throws IOException {
        return channel(Path.of(env("TLS_DIR")), "reports", env("ANALYSIS_HOST"), Integer.parseInt(env("ANALYSIS_PORT")));
    }

    @Bean(destroyMethod = "shutdown")
    @DependsOnDatabaseInitialization
    Server reportsServer(JdbcTemplate jdbc, TransactionTemplate transaction) throws IOException {
        var clock = Clock.systemUTC();
        var archive = PrivateObjects.disk(Path.of(env("OBJECT_DIR")));
        var rpc = new ReportRpc(studiesChannel(), analysisChannel(), new ReportStore(jdbc, transaction, clock),
                archive, clock);
        return server(Path.of(env("TLS_DIR")), "reports", Integer.parseInt(env("PORT")), "spiffe://uio/ms-01", rpc);
    }
}
