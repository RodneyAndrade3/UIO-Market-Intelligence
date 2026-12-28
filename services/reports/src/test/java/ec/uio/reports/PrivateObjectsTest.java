package ec.uio.reports;

import ec.uio.reports.application.ReportRevisions;
import ec.uio.reports.domain.Report.Actor;
import ec.uio.reports.domain.StudySnapshot;
import ec.uio.reports.domain.StudySnapshot.Cut;
import ec.uio.reports.domain.StudySnapshot.Study;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
