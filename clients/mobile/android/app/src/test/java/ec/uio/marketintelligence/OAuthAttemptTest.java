package ec.uio.marketintelligence;

import static org.junit.Assert.*;

import org.junit.Test;

public class OAuthAttemptTest {
    private static final String STATE = "abc123ef".repeat(8);
    private static final String CALLBACK = "https://login.example.test/access/android?state=" + STATE;
    private static final String CODE = CALLBACK + "&code=temporary-test";
    private static final String START = "https://project.example.test/auth/v1/authorize?provider=google"
        + "&redirect_to=https%3A%2F%2Flogin.example.test%2Faccess%2Fandroid%3Fstate%3D" + STATE
        + "&code_challenge=" + "A".repeat(43) + "&code_challenge_method=s256";

    private static OAuthAttempt start(String url) {
        return new OAuthAttempt("project.example.test", "login.example.test", url, STATE, 0);
    }

    @Test public void allowsOnlyBoundAttempts() {
        for (String url : new String[]{START, START.replace("google", "azure") + "&scopes=email"}) {
            var attempt = start(url);
            assertEquals(CODE, attempt.consume(CODE, 100));
            assertNull(attempt.consume(CODE, 101));
        }
    }

    @Test public void blocksUnexpectedDestinationsAndScopes() {
        for (String url : new String[]{START.replace("https:", "http:"), START.replace("project.", "other."),
                START.replace("test/auth", "test@foreign.example/auth"), START.replace("authorize", "other"),
                START.replace("login.", "untrusted."), START.replace("android", "web"), START.replace(STATE, "x"),
                START.replace("google", "azure"), START + "&scopes=email", START + "&provider=google",
                START.replace("google", "other"), START.replace("s256", "plain"), START.replace("AAAA", "xx"),
                START + "&skip_http_redirect=true", START + "#fragment", START + "&%70rovider=google"}) {
            assertThrows(IllegalArgumentException.class, () -> start(url));
        }
        assertThrows(IllegalArgumentException.class, () -> new OAuthAttempt("", "", START, STATE, 0));
        assertThrows(IllegalArgumentException.class, () -> new OAuthAttempt("project.example.test",
            "login.example.test", START, STATE.toUpperCase(), 0));
    }

    @Test public void ignoresUnrelatedLinksAndEnforcesExpiry() {
        var attempt = start(START);
        for (String link : new String[]{null, CODE.replace("login.", "example."), CODE.replace("android", "web"),
                CODE.replace(STATE, "x"), CODE.replace("https:", "http:"), CODE + "&state=" + STATE, CODE + "&code=second",
                CODE + "#access_token=bad", CODE + "&error=denied", CODE + "&extra=ignored", CALLBACK + "&code=%0a"}) {
            assertNull(attempt.consume(link, 1));
        }
        assertNull(attempt.consume(CODE, 300_000));
        assertEquals(CODE, start(START).consume(CODE, 299_999));
    }

    @Test public void cancellationIsSingleUseAndDoesNotReturnProviderDetails() {
        var attempt = start(START);
        assertEquals(CALLBACK + "&error=access_denied",
            attempt.consume(CALLBACK + "&error=denied&error_description=private-test-detail", 1));
        assertNull(attempt.consume(CODE, 2));
    }
}
