package ec.uio.accountsaccess.adapters.in;

import ec.uio.contracts.reports.v1.ExpectedRevision;
import ec.uio.contracts.reports.v1.OwnerNote;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

final class ReportCommands {
    private static final Set<String> TOPICS = Set.of("BUSINESS", "GEOGRAPHY", "COMPETITION", "PRODUCTS",
            "PRICES", "SUPPLIERS", "SURVEYS", "OPPORTUNITIES", "RISKS", "GAPS", "PRELIMINARY_CONCLUSIONS");

    private ReportCommands() {}

    static JsonNode body(HttpServletRequest request, String... fields) {
        var value = GapCommands.body(request, 1024 * 1024);
        exact(value, fields);
        return value;
    }

    private static void exact(JsonNode node, String... fields) {
        if (node == null || !node.isObject() || !Set.of(fields).equals(Set.copyOf(node.propertyNames()))) {
            throw new IllegalArgumentException();
        }
    }

    static ExpectedRevision expected(JsonNode value) {
        exact(value, "revisionId", "version", "digest");
        String id = string(value, "revisionId");
        String digest = string(value, "digest");
        if (!UUID.fromString(id).toString().equals(id) || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException();
        }
        return ExpectedRevision.newBuilder().setRevisionId(id)
                .setVersion(GapCommands.version(value, "version", 1)).setDigest(digest).build();
    }

    static List<OwnerNote> notes(JsonNode value) {
        if (!value.isArray() || value.size() > 100) throw new IllegalArgumentException();
        var notes = new ArrayList<OwnerNote>();
        for (var item : value) {
            exact(item, "topic", "text");
            String topic = string(item, "topic");
            String text = string(item, "text");
            if (!TOPICS.contains(topic) || text.isBlank() || text.length() > 2048) throw new IllegalArgumentException();
            notes.add(OwnerNote.newBuilder().setTopic(topic).setText(text).build());
        }
        return notes;
    }

    static String ticket(JsonNode value) {
        String ticket = string(value, "ticket");
        if (!ticket.matches("[a-zA-Z0-9_-]{43}")) throw new IllegalArgumentException();
        return ticket;
    }

    private static String string(JsonNode value, String field) {
        if (!value.path(field).isString()) throw new IllegalArgumentException();
        return value.get(field).stringValue();
    }
}
