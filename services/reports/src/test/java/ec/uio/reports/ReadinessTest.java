package ec.uio.reports;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("postgres")
class ReadinessTest {
    @EnableAutoConfiguration
    static class ProbeApplication {}

    @Test
    void readinessRequiresADatabaseAndDoesNotExposeDetails() throws Exception {
        var port = Integer.parseInt(System.getenv("REPORTS_TEST_PORT"));
        try (var app = SpringApplication.run(ProbeApplication.class,
                "--spring.main.web-application-type=servlet", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + port + "/reports_test",
                "--spring.datasource.username=reports_tester",
                "--spring.datasource.password=" + System.getenv("REPORTS_TEST_PASSWORD"));
             var client = HttpClient.newHttpClient()) {
            var base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            var request = HttpRequest.newBuilder(URI.create(base + "/actuator/health/readiness")).GET().build();
            var up = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(up.statusCode()).isEqualTo(200);
            assertThat(up.body()).isEqualTo("{\"status\":\"UP\"}");
            var env = HttpRequest.newBuilder(URI.create(base + "/actuator/env")).GET().build();
            assertThat(client.send(env, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
            app.getBean(HikariDataSource.class).close();
            var down = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(down.statusCode()).isEqualTo(503);
            assertThat(down.body()).isEqualTo("{\"status\":\"DOWN\"}");
        }
    }
}
