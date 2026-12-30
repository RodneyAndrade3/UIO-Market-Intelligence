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
    void priceMetadataIsOptionalAndExtendsOnlyClassifiedFingerprints() {
        var header = "product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus";
        var row = "Rice,bag,1,kg,USD,1,,00000000-0000-0000-0000-000000000001,false,INCLUDED";
        var original = CsvPreparation.parse(Type.PRICE, (header + "\n" + row).getBytes(StandardCharsets.UTF_8))
                .getFirst().value();
        var extended = header + ",category,characteristics\n" + row;
        var empty = CsvPreparation.parse(Type.PRICE, (extended + ",,").getBytes(StandardCharsets.UTF_8))
                .getFirst().value();
        var classified = CsvPreparation.parse(Type.PRICE, (extended + ",grain,brown").getBytes(StandardCharsets.UTF_8))
                .getFirst().value();
        assertEquals(original, empty);
        assertEquals("grain", classified.price().category());
        assertEquals("brown", classified.price().characteristics());
        var today = java.time.LocalDate.of(2026, 12, 1);
        org.junit.jupiter.api.Assertions.assertNotEquals(original.fingerprint(today), classified.fingerprint(today));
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
