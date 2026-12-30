package ec.uio.evidence;

import ec.uio.evidence.domain.EvidenceProblem;
import ec.uio.evidence.domain.EvidenceValue;
import ec.uio.evidence.domain.EvidenceValue.Supplier;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SupplierCompatibilityTest {
    private static final LocalDate OBSERVED = LocalDate.parse("2026-10-01");
    private static final String LEGACY = """
            {"name":"Synthetic","input":"beans","location":"Quito","coverage":"Center","unit":"kg",
             "minimumQuantity":1,"currency":"USD","amount":12,"validThrough":"2026-11-01",
             "delivery":"Pickup","conditions":"Cash"}
            """;
    private final JsonMapper json = new EvidenceConfiguration().evidenceJson();

    @Test
    void oldDocumentsKeepTheirOriginalFingerprint() {
        Supplier legacy = json.readValue(LEGACY, Supplier.class);
        assertNull(legacy.confirmationReference());
        assertEquals("1372105df5ebcf40c6d7e7f98e3a03e6eac3772d12ce2e07674972b23322335a",
                new EvidenceValue(null, null, legacy).fingerprint(OBSERVED));

        var document = (tools.jackson.databind.node.ObjectNode) json.readTree(LEGACY);
        document.put("confirmationReference", "quote:" + UUID.randomUUID());
        Supplier confirmed = json.treeToValue(document, Supplier.class);
        assertEquals(confirmed, json.readValue(json.writeValueAsBytes(confirmed), Supplier.class));
        assertNotEquals(new EvidenceValue(null, null, legacy).fingerprint(OBSERVED),
                new EvidenceValue(null, null, confirmed).fingerprint(OBSERVED));
    }

    @Test
    void confirmationNeedsAnOpaqueReferenceAmountAndValidity() {
        var value = json.readValue(LEGACY, Supplier.class);
        assertThrows(EvidenceProblem.class, () -> new Supplier(value.name(), value.input(), value.location(),
                value.coverage(), null, value.unit(), value.minimumQuantity(), value.currency(), value.amount(),
                null, value.validThrough(), value.delivery(), value.conditions(), "raw@example.invalid"));
        assertThrows(EvidenceProblem.class, () -> new Supplier(value.name(), value.input(), value.location(),
                value.coverage(), null, value.unit(), value.minimumQuantity(), value.currency(), null,
                "Quote needed", null, value.delivery(), value.conditions(), "quote:" + UUID.randomUUID()));
    }
}
