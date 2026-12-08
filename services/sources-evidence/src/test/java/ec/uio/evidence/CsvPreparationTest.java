package ec.uio.evidence;

import ec.uio.evidence.application.CsvPreparation;
import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue.Type;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CsvPreparationTest {
    @Test
    void physicalLineNumbersSurviveQuotedCommasAndMultilineRecords() {
        String input = "\uFEFFname,activity,address,latitude,longitude\r\n"
                + "\"Cafe, Quito\",cafeteria,\"Line A\r\nLine B\",,\r\n"
                + "Other,cafeteria,,0,0\r\n"
                + "\"Unfinished";
        var rows = CsvPreparation.parse(Type.ESTABLISHMENT, input.getBytes(StandardCharsets.UTF_8));
        assertEquals(3, rows.size());
        assertEquals("Cafe, Quito", rows.getFirst().value().establishment().name());
        assertNull(rows.getFirst().error());
        assertEquals(4, rows.get(1).line());
        assertNotNull(rows.get(1).error());
        assertEquals(5, rows.getLast().line());
        assertEquals("Malformed CSV record", rows.getLast().error());
    }

    @Test
    void limitsOriginalBytesAndRejectsInvalidEncoding() {
        var error = assertThrows(EvidenceProblem.class, () ->
                CsvPreparation.parse(Type.PRICE, new byte[CsvPreparation.MAX_BYTES + 1]));
        assertEquals(EvidenceProblem.Kind.TOO_LARGE, error.kind());
        assertEquals("CSV must be UTF-8",
                CsvPreparation.parse(Type.PRICE, new byte[] {(byte) 0xFF}).getFirst().error());
    }
}
