package ec.uio.accountsaccess.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.contracts.reports.v1.ExpectedRevision;
import io.grpc.Status;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** One sequential transfer, private to one account, study, report, approval and current analysis. */
final class PrivateDownloads implements AutoCloseable {
    static final int MAX_SIZE = 20_000_000;
    static final int BLOCK_SIZE = 1024 * 1024;
    static final int GLOBAL_LIMIT = 4;
    static final int ACCOUNT_LIMIT = 2;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ByteString HEADER = ByteString.copyFromUtf8("%PDF-");
    private final Clock clock;
    private final Map<String, Transfer> active = new HashMap<>();
    private final Map<UUID, Integer> pending = new HashMap<>();
    private final java.util.concurrent.ScheduledExecutorService cleanup =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("pdf-expiry").factory());

    record Scope(UUID owner, UUID study, UUID report) {}
    record Cut(long studyVersion, long evidenceVersion, long planRevision) {}
    record Approval(Scope scope, ExpectedRevision revision, Cut cut) {}
    record Ticket(String ticket, Instant expiresAt, int size, String sha256) {
        @Override public String toString() { return "Private ticket"; }
    }
    private record Transfer(Approval approval, Instant expiresAt, ByteString bytes, int offset) {}

    PrivateDownloads(Clock clock) {
        this.clock = clock;
        cleanup.scheduleWithFixedDelay(this::prune, 30, 30, TimeUnit.SECONDS);
    }

    private synchronized void prune() {
        Instant now = clock.instant();
        active.values().removeIf(t -> !t.expiresAt().isAfter(now));
    }

    private synchronized void reserve(UUID owner) {
        prune();
        long total = active.size() + pending.values().stream().mapToInt(Integer::intValue).sum();
        long account = active.values().stream().filter(t -> t.approval().scope().owner().equals(owner)).count()
                + pending.getOrDefault(owner, 0);
        if (total >= GLOBAL_LIMIT || account >= ACCOUNT_LIMIT) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
        pending.merge(owner, 1, Integer::sum);
    }

    Ticket issue(Approval approval, Supplier<ByteString> render) {
        UUID owner = approval.scope().owner();
        reserve(owner);
        try {
            ByteString bytes = render.get();
            if (bytes.size() > MAX_SIZE || !bytes.startsWith(HEADER)) throw Status.FAILED_PRECONDITION.asRuntimeException();
            String digest = digest(bytes);
            byte[] nonce = new byte[32];
            RANDOM.nextBytes(nonce);
            String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
            Instant expiry = clock.instant().plusSeconds(300);
            synchronized (this) {
                active.put(ticket, new Transfer(approval, expiry, bytes, 0));
            }
            return new Ticket(ticket, expiry, bytes.size(), digest);
        } finally {
            synchronized (this) { pending.compute(owner, (key, count) -> count == 1 ? null : count - 1); }
        }
    }

    private static String digest(ByteString bytes) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            bytes.asReadOnlyByteBufferList().forEach(hash::update);
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    synchronized Approval authorize(String ticket, Scope scope, long offset) {
        prune();
        var transfer = active.get(ticket);
        if (transfer == null || !transfer.approval().scope().equals(scope)) throw Status.NOT_FOUND.asRuntimeException();
        if (transfer.offset() != offset) throw Status.FAILED_PRECONDITION.asRuntimeException();
        return transfer.approval();
    }

    // Called after remote reauthorization. A concurrent cancel, expiry or replay must still prevent delivery.
    synchronized byte[] take(String ticket, Scope scope, long offset) {
        var approval = authorize(ticket, scope, offset);
        var current = active.remove(ticket);
        int end = Math.min(current.bytes().size(), current.offset() + BLOCK_SIZE);
        if (end < current.bytes().size()) {
            active.put(ticket, new Transfer(approval, current.expiresAt(), current.bytes(), end));
        }
        return current.bytes().substring(current.offset(), end).toByteArray();
    }

    synchronized void revoke(String ticket, Scope scope) {
        var current = active.get(ticket);
        if (current != null && current.approval().scope().equals(scope)) active.remove(ticket);
    }

    @Override public synchronized void close() {
        cleanup.shutdownNow();
        active.clear();
    }
}
