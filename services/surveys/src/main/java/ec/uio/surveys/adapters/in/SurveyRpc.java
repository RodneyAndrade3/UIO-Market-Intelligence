package ec.uio.surveys.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.contracts.surveys.v1.OwnerAction;
import ec.uio.contracts.surveys.v1.OwnerRequest;
import ec.uio.contracts.surveys.v1.PublicRequest;
import ec.uio.contracts.surveys.v1.SurveyReply;
import ec.uio.contracts.surveys.v1.SurveysGrpc;
import ec.uio.surveys.adapters.out.StudyAuthorization;
import ec.uio.surveys.application.Publications;
import ec.uio.surveys.domain.Questionnaire.Content;
import ec.uio.surveys.domain.Questionnaire.PrivateResourceNotFound;
import ec.uio.surveys.domain.SurveyResponses.Stop;
import ec.uio.surveys.domain.SurveyResponses.Submission;
import ec.uio.surveys.domain.SurveyResponses.Window;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

public final class SurveyRpc extends SurveysGrpc.SurveysImplBase {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .withCoercionConfig(String.class, config -> config
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            .build();
    private final StudyAuthorization authorization;
    private final Publications publications;

    private record Empty() {}
    private record Create(Content content) {}
    private record Edit(long version, Content content) {}
    private record Approve(long version, boolean audienceConfirmed) {}
    private record Publish(long version, String opensAt, String closesAt, String noticeVersion) {}

    public SurveyRpc(StudyAuthorization authorization, Publications publications) {
        this.authorization = authorization;
        this.publications = publications;
    }

    @Override
    public void owner(OwnerRequest request, StreamObserver<SurveyReply> response) {
        reply(response, () -> execute(request));
    }

    private Object execute(OwnerRequest request) throws SQLException {
        var action = request.getAction();
        boolean write = switch (action) {
            case LIST, READ, SUMMARY -> false;
            case CREATE, EDIT, APPROVE, PUBLISH, CLOSE, REVOKE -> true;
            default -> throw new IllegalArgumentException();
        };
        var owner = authorization.resolve(request.getAccess(), write);
        var actor = owner.actor();
        var study = owner.study();
        var drafts = publications.drafts();
        var data = request.getPayload();
        boolean collection = action == OwnerAction.LIST || action == OwnerAction.CREATE;
        if (collection != request.getId().isEmpty()) throw new IllegalArgumentException();
        UUID id = collection ? null : UUID.fromString(request.getId());
        if (id != null && !id.toString().equalsIgnoreCase(request.getId())) throw new IllegalArgumentException();
        return switch (action) {
            case LIST -> {
                empty(data);
                yield Map.of("items", drafts.list(actor, study));
            }
            case READ -> {
                empty(data);
                yield drafts.read(actor, study, id);
            }
            case CREATE -> drafts.create(actor, study, requireContent(parse(data, Create.class).content()));
            case EDIT -> {
                var edit = parse(data, Edit.class);
                yield drafts.edit(actor, study, id, edit.version(), requireContent(edit.content()));
            }
            case APPROVE -> {
                var approve = parse(data, Approve.class);
                yield drafts.approve(actor, study, id, approve.version(), approve.audienceConfirmed());
            }
            case PUBLISH -> {
                var publish = parse(data, Publish.class);
                if (publish.opensAt() == null || publish.closesAt() == null || !"v1".equals(publish.noticeVersion())) {
                    throw new IllegalArgumentException();
                }
                var window = new Window(Instant.parse(publish.opensAt()), Instant.parse(publish.closesAt()), "v1");
                yield Map.of("token", publications.publish(actor, study, id, publish.version(), window));
            }
            case CLOSE, REVOKE -> {
                empty(data);
                publications.stop(actor, study, id, action == OwnerAction.CLOSE ? Stop.CLOSED : Stop.REVOKED);
                yield Map.of();
            }
            case SUMMARY -> {
                empty(data);
                yield publications.summary(actor, study, id);
            }
            default -> throw new IllegalArgumentException();
        };
    }

    @Override
    public void publicForm(PublicRequest request, StreamObserver<SurveyReply> response) {
        reply(response, () -> {
            if (!request.getSubmit()) {
                empty(request.getPayload());
                return publications.form(request.getToken());
            }
            var submission = parse(request.getPayload(), Submission.class);
            if (!"v1".equals(submission.noticeVersion())) throw new IllegalArgumentException();
            return publications.submit(request.getToken(), submission);
        });
    }

    private static Content requireContent(Content content) {
        if (content == null) throw new IllegalArgumentException();
        return content;
    }

    private static void empty(ByteString data) {
        if (!data.isEmpty()) parse(data, Empty.class);
    }

    static <T> T parse(ByteString data, Class<T> type) {
        if (!data.isValidUtf8()) throw new IllegalArgumentException();
        try {
            T value = JSON.readValue(data.toStringUtf8(), type);
            if (value == null) throw new IllegalArgumentException();
            return value;
        } catch (JacksonException error) {
            throw new IllegalArgumentException("INVALID_SURVEY_FIELDS");
        }
    }

    @FunctionalInterface
    private interface Command {
        Object run() throws SQLException;
    }

    private static void reply(StreamObserver<SurveyReply> response, Command command) {
        try {
            byte[] data = JSON.writeValueAsBytes(command.run());
            response.onNext(SurveyReply.newBuilder().setPayload(ByteString.copyFrom(data)).build());
            response.onCompleted();
        } catch (PrivateResourceNotFound hidden) {
            fail(response, Status.NOT_FOUND);
        } catch (IllegalArgumentException | DateTimeException invalid) {
            fail(response, Status.INVALID_ARGUMENT);
        } catch (IllegalStateException conflict) {
            fail(response, switch (String.valueOf(conflict.getMessage())) {
                case "SURVEY_RATE_LIMIT", "SURVEY_LIMIT_REACHED", "RESPONSE_LIMIT_REACHED" -> Status.RESOURCE_EXHAUSTED;
                case "REQUEST_CONFLICT", "PUBLICATION_CONFLICT" -> Status.ALREADY_EXISTS;
                case "STALE_QUESTIONNAIRE", "STALE_STUDY_SCOPE", "APPROVED_REVISION_REQUIRED",
                     "ALREADY_APPROVED", "INCOMPLETE_QUESTIONNAIRE", "AUDIENCE_NOT_CONFIRMED" -> Status.FAILED_PRECONDITION;
                default -> Status.UNAVAILABLE;
            });
        } catch (StatusRuntimeException remote) {
            fail(response, switch (remote.getStatus().getCode()) {
                case PERMISSION_DENIED, NOT_FOUND -> Status.NOT_FOUND;
                case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
                case FAILED_PRECONDITION -> Status.FAILED_PRECONDITION;
                default -> Status.UNAVAILABLE;
            });
        } catch (SQLException | RuntimeException unexpected) {
            fail(response, Status.UNAVAILABLE);
        }
    }

    private static void fail(StreamObserver<SurveyReply> response, Status status) {
        response.onError(status.withDescription("SURVEY_" + status.getCode().name()).asRuntimeException());
    }
}
