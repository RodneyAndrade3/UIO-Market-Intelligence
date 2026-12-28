package ec.uio.reports;

import ec.uio.reports.application.ReportRevisions.Revision;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

/** Write-only archive. The owner receives bytes through the authenticated RPC, never a storage URL. */
@FunctionalInterface
interface PrivateObjects {
    void save(Revision revision, byte[] pdf) throws IOException;

    static String key(Revision revision) {
        UUID id = revision.content().revisionId();
        return id + "-" + revision.digest() + ".pdf";
    }

    static PrivateObjects disk(Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) throw new IOException("Unsafe archive root");
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            var mode = PosixFilePermissions.fromString("rwx------");
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(mode));
            if (!Files.getPosixFilePermissions(directory).equals(mode)) {
                throw new IOException("Archive must be a private directory with mode 0700");
            }
        } else {
            Files.createDirectories(directory);
        }
        return (revision, pdf) -> {
            Path target = directory.resolve(key(revision));
            Path temp = Files.createTempFile(directory, "report-", ".tmp");
            try {
                Files.write(temp, pdf);
                Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        };
    }

    static PrivateObjects s3(S3Client client, String bucket, String owner) {
        if (!owner.matches("[0-9]{12}") || bucket.isBlank()) throw new IllegalArgumentException("INVALID_BUCKET");
        return (revision, pdf) -> client.putObject(request -> request.bucket(bucket).expectedBucketOwner(owner)
                .key("private/reports/" + key(revision)).contentType("application/pdf")
                .cacheControl("private, no-store").serverSideEncryption(ServerSideEncryption.AES256),
                RequestBody.fromBytes(pdf));
    }
}
