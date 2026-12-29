package ec.uio.accountsaccess.adapters.in;

import com.google.protobuf.ByteString;
import ec.uio.accountsaccess.domain.Account;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.contracts.surveys.v1.OwnerAction;
import ec.uio.contracts.surveys.v1.OwnerRequest;
import ec.uio.contracts.surveys.v1.PublicRequest;
import ec.uio.contracts.surveys.v1.SurveyReply;
import ec.uio.contracts.surveys.v1.SurveysGrpc.SurveysBlockingStub;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.core.JacksonException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SurveyControllerTest {
    private final Account actor = new Account(UUID.randomUUID(),
            new ExternalIdentity("https://issuer.example.test", UUID.randomUUID()),
            true, true, Set.of(Account.Role.STUDY_OWNER));
    private final UUID study = UUID.randomUUID();
    private final UUID survey = UUID.randomUUID();
    private final SurveysBlockingStub client = mock(SurveysBlockingStub.class);
    private final SurveyController controller = new SurveyController(client);
    private final SurveyReply reply = SurveyReply.newBuilder()
            .setPayload(ByteString.copyFromUtf8("{\"status\":\"ok\"}")).build();

    private static MockHttpServletRequest body(String json) {
        var request = new MockHttpServletRequest();
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private void enableClient() {
        when(client.withDeadlineAfter(5, TimeUnit.SECONDS)).thenReturn(client);
    }

    @Test void readsAreScopedToTheOwnerAndNeedNoWriteRevision() {
        enableClient();
        when(client.owner(any())).thenReturn(reply);
        var result = controller.read(actor, study, null);
        controller.read(actor, study, survey);
        controller.summary(actor, study, survey);
        var requests = ArgumentCaptor.forClass(OwnerRequest.class);
        verify(client, org.mockito.Mockito.times(3)).owner(requests.capture());
        assertThat(requests.getAllValues()).extracting(OwnerRequest::getAction)
                .containsExactly(OwnerAction.LIST, OwnerAction.READ, OwnerAction.SUMMARY);
        assertThat(requests.getAllValues()).extracting(OwnerRequest::getId)
                .containsExactly("", survey.toString(), survey.toString());
        for (var request : requests.getAllValues()) {
            assertThat(request.getAccess().getStudyId()).isEqualTo(study.toString());
            assertThat(request.getAccess().getActor().getAccountId()).isEqualTo(actor.id().toString());
            assertThat(request.getAccess().hasExpected()).isFalse();
            assertThat(request.getPayload().isEmpty()).isTrue();
        }
        assertThat(result.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(result.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(result.getBody()).isEqualTo(reply.getPayload().toByteArray());
    }

    @ParameterizedTest
    @CsvSource({", CREATE, 201", "edit, EDIT, 200", "approve, APPROVE, 200", "publish, PUBLISH, 200",
            "close, CLOSE, 200", "revoke, REVOKE, 200"})
    void writesForwardExpectedRevisionAndOriginalPayload(String action, OwnerAction expected, int status) {
        enableClient();
        when(client.owner(any())).thenReturn(reply);
        String json = "{\"title\":\"Encuesta de café\"}";
        var request = body(json);
        request.addHeader("X-Study-Scope", "scope-1");
        request.addHeader("X-Study-Version", "12");
        request.addHeader("X-Study-Control-Epoch", "3");
        request.addHeader("X-Study-Scope-Version", "5");
        var response = controller.change(actor, study, action == null ? null : survey, action, request);
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        var capture = ArgumentCaptor.forClass(OwnerRequest.class);
        verify(client).owner(capture.capture());
        var command = capture.getValue();
        assertThat(command.getAction()).isEqualTo(expected);
        assertThat(command.getId()).isEqualTo(action == null ? "" : survey.toString());
        assertThat(command.getPayload().toStringUtf8()).isEqualTo(json);
        var revision = command.getAccess().getExpected();
        assertThat(revision.getScopeReference()).isEqualTo("scope-1");
        assertThat(revision.getStudyVersion()).isEqualTo(12);
        assertThat(revision.getControlEpoch()).isEqualTo(3);
        assertThat(revision.getScopeVersion()).isEqualTo(5);
    }

    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {"  "})
    void rejectsMissingOrBlankScopeBeforeCallingSurveys(String scope) {
        var request = body("{}");
        if (scope != null) request.addHeader("X-Study-Scope", scope);
        request.addHeader("X-Study-Version", "12");
        request.addHeader("X-Study-Control-Epoch", "3");
        request.addHeader("X-Study-Scope-Version", "5");
        assertThrows(IllegalArgumentException.class, () -> controller.change(actor, study, null, null, request));
        verifyNoInteractions(client);
    }

    @Test void publicCallsKeepCapabilitySeparateFromSubmission() {
        enableClient();
        when(client.publicForm(any())).thenReturn(reply);
        controller.participate("form", body("{\"token\":\"public-link\"}"));
        var response = controller.participate("responses",
                body("{\"token\":\"public-link\",\"submission\":{\"answer\":1}}"));
        var capture = ArgumentCaptor.forClass(PublicRequest.class);
        verify(client, org.mockito.Mockito.times(2)).publicForm(capture.capture());
        var form = capture.getAllValues().getFirst();
        assertThat(form.getToken()).isEqualTo("public-link");
        assertThat(form.getSubmit()).isFalse();
        assertThat(form.getPayload().isEmpty()).isTrue();
        var submission = capture.getValue();
        assertThat(submission.getToken()).isEqualTo("public-link");
        assertThat(submission.getSubmit()).isTrue();
        assertThat(submission.getPayload().toStringUtf8()).isEqualTo("{\"answer\":1}");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "form|''", "form|[]", "form|{}", "form|{\"token\":42}",
            "form|{\"token\":\"x\",\"actor\":\"owner\"}", "form|{\"token\":\"x\",\"token\":\"y\"}",
            "form|{\"token\":\"x\"} {}", "responses|{\"token\":\"x\"}",
            "responses|{\"token\":\"x\",\"submission\":[]}"})
    void malformedPublicInputIsRejectedLocally(String operation, String json) {
        var failure = assertThrows(RuntimeException.class, () -> controller.participate(operation, body(json)));
        assertThat(failure).isInstanceOfAny(IllegalArgumentException.class, JacksonException.class);
        var response = controller.invalid(failure);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isEqualTo(Map.of("code", "INVALID_REQUEST"));
        verifyNoInteractions(client);
    }

    @Test void oversizedInputIsRejectedBeforeParsing() {
        var request = body("x".repeat(128 * 1024 + 1));
        var failure = assertThrows(IllegalArgumentException.class, () -> controller.participate("form", request));
        assertThat(controller.invalid(failure).getStatusCode().value()).isEqualTo(413);
        verifyNoInteractions(client);
    }
}
