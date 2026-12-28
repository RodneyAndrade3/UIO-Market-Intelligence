package ec.uio.marketintelligence;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Holds one verified download only until the user selects a document provider. */
final class ReportBuffer implements AutoCloseable {
    static final int CHUNK = 48 * 1024;
    static final int MAX_SIZE = 20_000_000;
    private final byte[] bytes;
    private int written;
    private boolean sealed;

    ReportBuffer(int size) {
        if (size < 5 || size > MAX_SIZE) throw new IllegalArgumentException();
        bytes = new byte[size];
    }

    void append(int offset, byte[] block) {
        if (sealed || offset != written || block.length < 1 ||
            block.length != Math.min(CHUNK, bytes.length - written)) throw new IllegalArgumentException();
        System.arraycopy(block, 0, bytes, written, block.length);
        written += block.length;
    }

    byte[] seal() {
        if (sealed || written != bytes.length ||
            !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
            throw new IllegalStateException();
        }
        sealed = true;
        return bytes;
    }

    @Override public void close() {
        sealed = true;
        Arrays.fill(bytes, (byte) 0);
    }
}
