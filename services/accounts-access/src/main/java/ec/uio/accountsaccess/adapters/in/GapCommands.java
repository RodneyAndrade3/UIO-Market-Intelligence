package ec.uio.accountsaccess.adapters.in;

import ec.uio.contracts.analysis.v1.DecisionRequest;
import ec.uio.contracts.analysis.v1.PlanRequest;
import ec.uio.contracts.studies.v1.StudyAccess;
import ec.uio.contracts.studies.v1.StudyRevision;
import io.grpc.Status;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class GapCommands {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    static final int MAX_BYTES = 16 * 1024;
    private static final Set<String> FIELDS = Set.of("studyVersion", "evidenceVersion", "expectedRevision",
            "topic", "action", "text", "evidenceId", "evidenceRevision");
    private static final Set<String> TOPICS = Set.of("CUSTOMERS", "COMPETITION", "PRODUCTS", "PRICES", "SUPPLIERS");

    private GapCommands() {}

    static StudyAccess write(StudyAccess access, HttpServletRequest request) {
        String reference = header(request, "X-Study-Scope");
        long scope = number(header(request, "X-Study-Scope-Version"), 1);
        if (reference.isBlank() || reference.length() > 200 || scope > Integer.MAX_VALUE) throw new IllegalArgumentException();
        return access.toBuilder().setExpected(StudyRevision.newBuilder()
                .setStudyVersion(number(header(request, "X-Study-Version"), 1))
                .setControlEpoch(number(header(request, "X-Study-Control-Epoch"), 0))
                .setScopeReference(reference)
                .setScopeVersion((int) scope)).build();
    }

    static JsonNode body(HttpServletRequest request) {
        return body(request, MAX_BYTES);
    }

    static JsonNode body(HttpServletRequest request, int limit) {
        if (request.getQueryString() != null) throw new IllegalArgumentException();
        try {
            byte[] bytes = request.getInputStream().readNBytes(limit + 1);
            if (bytes.length > limit) throw new TooLarge();
            JsonNode value = JSON.readTree(bytes);
            if (!value.isObject()) throw new IllegalArgumentException();
            return value;
        } catch (IOException failure) {
            throw new IllegalArgumentException();
        }
    }

    static PlanRequest read(StudyAccess access, HttpServletRequest request) {
        if (request.getParameterMap().size() != 2) throw new IllegalArgumentException();
        return PlanRequest.newBuilder().setAccess(access)
                .setStudyVersion(number(parameter(request, "studyVersion"), 1))
                .setEvidenceVersion(number(parameter(request, "evidenceVersion"), 0)).build();
    }

    static DecisionRequest decision(StudyAccess access, JsonNode body) {
        if (!FIELDS.containsAll(body.propertyNames())) throw new IllegalArgumentException();
        var plan = PlanRequest.newBuilder().setAccess(access)
                .setStudyVersion(version(body, "studyVersion", 1))
                .setEvidenceVersion(version(body, "evidenceVersion", 0)).build();
        if (plan.getStudyVersion() != access.getExpected().getStudyVersion()) {
            throw Status.FAILED_PRECONDITION.asRuntimeException();
        }
        String topic = text(body, "topic");
        if (!TOPICS.contains(topic)) throw new IllegalArgumentException();
        var action = DecisionRequest.Action.valueOf(text(body, "action"));
        var command = DecisionRequest.newBuilder().setPlan(plan)
                .setExpectedRevision(version(body, "expectedRevision", 1)).setTopic(topic).setAction(action);
        boolean hasText = body.has("text");
        boolean link = body.has("evidenceId") || body.has("evidenceRevision");
        switch (action) {
            case EDIT -> {
                if (link) throw new IllegalArgumentException();
                command.setText(text(body, "text"));
            }
            case COMPLETE -> {
                if (!link && !hasText) throw new IllegalArgumentException();
                if (hasText) command.setText(text(body, "text"));
                if (link) {
                    String id = text(body, "evidenceId");
                    if (!UUID.fromString(id).toString().equalsIgnoreCase(id)) throw new IllegalArgumentException();
                    command.setEvidenceId(id).setEvidenceVersion(version(body, "evidenceRevision", 1));
                }
            }
            case ACCEPT, DISMISS, START -> {
                if (hasText || link) throw new IllegalArgumentException();
            }
            default -> throw new IllegalArgumentException();
        }
        return command.build();
    }

    static long version(JsonNode obj, String field, int minimum) {
        var value = obj.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < minimum) {
            throw new IllegalArgumentException();
        }
        return value.longValue();
    }

    private static String text(JsonNode obj, String field) {
        var value = obj.path(field);
        if (!value.isString() || value.stringValue().isBlank() || value.stringValue().length() > 2000) {
            throw new IllegalArgumentException();
        }
        return value.stringValue();
    }

    private static String header(HttpServletRequest request, String name) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new IllegalArgumentException();
        return values.getFirst();
    }

    private static String parameter(HttpServletRequest request, String name) {
        var values = request.getParameterValues(name);
        if (values == null || values.length != 1) throw new IllegalArgumentException();
        return values[0];
    }

    private static long number(String value, int minimum) {
        if (!value.matches("[0-9]{1,19}")) throw new IllegalArgumentException();
        long result = Long.parseLong(value);
        if (result < minimum) throw new IllegalArgumentException();
        return result;
    }

    static final class TooLarge extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
    }
}
