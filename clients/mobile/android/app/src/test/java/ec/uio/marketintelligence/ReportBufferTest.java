package ec.uio.marketintelligence;

import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class ReportBufferTest {
    private final byte[] header = "%PDF-".getBytes(StandardCharsets.US_ASCII);

    @Test public void boundsAllocation() {
        assertThrows(IllegalArgumentException.class, () -> new ReportBuffer(-1));
        assertThrows(IllegalArgumentException.class, () -> new ReportBuffer(4));
        assertThrows(IllegalArgumentException.class, () -> new ReportBuffer(20_000_001));
    }

    @Test public void rejectsMalformedAndIncompleteDocuments() {
        try (var file = new ReportBuffer(5)) {
            assertThrows(IllegalStateException.class, file::seal);
            assertThrows(IllegalArgumentException.class, () -> file.append(0, new byte[6]));
            file.append(0, new byte[5]);
            assertThrows(IllegalStateException.class, file::seal);
        }
    }

    @Test public void acceptsOnlyOrderedBlocksAndClearsOnClose() {
        var file = new ReportBuffer(ReportBuffer.CHUNK + 1);
        byte[] first = new byte[ReportBuffer.CHUNK];
        System.arraycopy(header, 0, first, 0, 5);
        assertThrows(IllegalArgumentException.class, () -> file.append(1, first));
        assertThrows(IllegalArgumentException.class, () -> file.append(0, header));
        file.append(0, first);
        assertThrows(IllegalArgumentException.class, () -> file.append(0, first));
        file.append(first.length, new byte[]{9});
        byte[] result = file.seal();
        assertEquals(9, result[first.length]);
        assertThrows(IllegalStateException.class, file::seal);
        file.close();
        assertArrayEquals(new byte[result.length], result);
    }

    @Test public void cannotReuseCancelledBuffer() {
        var file = new ReportBuffer(5);
        file.close();
        assertThrows(IllegalArgumentException.class, () -> file.append(0, header));
        assertThrows(IllegalStateException.class, file::seal);
    }
}
