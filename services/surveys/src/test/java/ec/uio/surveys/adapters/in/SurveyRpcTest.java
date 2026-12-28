package ec.uio.surveys.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SurveyRpcTest {
    private static final String ENTRY = """
            {"requestId":"dead0001-0000-4000-8000-000000000001","version":1,
             "noticeVersion":"v1","accepted":true,"answers":[{"position":1,"values":["Sí"]}]}
            """;
    private static final String DRAFT = """
            {"title":"Café","questions":[]}
            """;

    @Test
    void readsUtf8AndPreservesExplicitConsent() {
        assertEquals("Sí", SurveyRpc.parse(ByteString.copyFromUtf8(ENTRY), Submission.class)
                .answers().getFirst().values().getFirst());
        assertEquals("Café", SurveyRpc.parse(ByteString.copyFromUtf8(DRAFT), Content.class).title());
    }

    @Test
    void rejectsUnknownFieldsDuplicateKeysNullAndExtraJsonDocuments() {
        for (String invalid : new String[]{DRAFT.replace("[]", "[],\"ownerAccountId\":\"x\""),
                DRAFT.replace("[]", "[],\"questions\":[]"), "null", DRAFT + DRAFT, DRAFT.replace("\"Café\"", "1")}) {
            assertThrows(IllegalArgumentException.class, () -> SurveyRpc.parse(ByteString.copyFromUtf8(invalid), Content.class));
        }
        assertThrows(IllegalArgumentException.class,
                () -> SurveyRpc.parse(ByteString.copyFrom(new byte[]{(byte) 0xff}), Content.class));
    }

    @Test
    void rejectsCoercedNumbersAndStringConsent() {
        for (String invalid : new String[]{ENTRY.replace("true", "\"true\""), ENTRY.replace("true", "1"),
                ENTRY.replace("\"version\":1", "\"version\":1.2"), ENTRY.replace("\"Sí\"", "2")}) {
            assertThrows(IllegalArgumentException.class, () ->
                    SurveyRpc.parse(ByteString.copyFromUtf8(invalid), Submission.class));
        }
    }
}
