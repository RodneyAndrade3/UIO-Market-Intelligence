package ec.uio.reports;

import com.sun.net.httpserver.HttpServer;
import ec.uio.reports.application.ReportRevisions;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Study;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivateObjectsTest {
    private final Actor actor = new Actor(randomUUID(), true, true, true);
    private final Study study = new Study(randomUUID(), actor.accountId(), new Cut(randomUUID(), 1, 1, Instant.EPOCH));
    private final ReportRevisions reports = new ReportRevisions(Clock.systemUTC());
    private final ReportRevisions.Revision draft = reports.create(actor, study,
            new StudySnapshot(study, "Quito", List.of("Límites"), Map.of()));
    private final ReportRevisions.Revision reviewed = reports.review(actor, study, draft.content().reportId(),
            draft.expected(), true);

    @Test
    void archivesAtomicallyUnderAnOpaqueNameAndRestrictsTheDirectory(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("private");
        var archive = PrivateObjects.disk(root);
        assertThrows(IllegalStateException.class, () -> PrivatePdfRenderer.render(draft));
        byte[] pdf = PrivatePdfRenderer.render(reviewed);
        archive.save(reviewed, pdf);
        archive.save(reviewed, pdf);
        try (var files = Files.list(root)) {
            var paths = files.toList();
            assertEquals(1, paths.size());
            assertArrayEquals(pdf, Files.readAllBytes(paths.getFirst()));
            assertFalse(paths.getFirst().toString().contains(actor.accountId().toString()));
        }
        if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(root));
        }
    }

    @Test
    void signsOneEncryptedPrivatePutAgainstALoopbackEndpoint() throws Exception {
        var endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var observed = new AtomicReference<List<String>>();
        endpoint.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                observed.set(List.of(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        headers.getFirst("Content-Type"), headers.getFirst("Cache-Control"),
                        headers.getFirst("x-amz-expected-bucket-owner"), headers.getFirst("x-amz-server-side-encryption"),
                        Boolean.toString(headers.containsKey("x-amz-acl"))));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        endpoint.start();
        try (var local = S3Client.builder()
                .endpointOverride(URI.create("http://127.0.0.1:" + endpoint.getAddress().getPort()))
                .forcePathStyle(true).region(Region.US_EAST_1).httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("synthetic", "fixture")))
                .build()) {
            assertThrows(IllegalArgumentException.class, () -> PrivateObjects.s3(local, "temporary", "unknown"));
            var adapter = PrivateObjects.s3(local, "temporary", "000000000000");
            adapter.save(reviewed, PrivatePdfRenderer.render(reviewed));
            assertTrue(observed.get().get(1).endsWith(".pdf"));
            assertEquals(List.of("PUT", "/temporary/private/reports/" + PrivateObjects.key(reviewed), "application/pdf",
                    "private, no-store", "000000000000", "AES256", "false"), observed.get());
        } finally {
            endpoint.stop(0);
        }
    }
}
