package ec.uio.marketintelligence;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

final class OAuthAttempt {
    static final long TIMEOUT_MS = 300_000;
    private final String callback;
    private final String state;
    private final long started;
    private boolean consumed;

    OAuthAttempt(String authHost, String callbackHost, String url, String state, long now) {
        if (authHost.isEmpty() || callbackHost.isEmpty() || state == null || !state.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException();
        }
        this.state = state;
        callback = "https://" + callbackHost + "/access/android";
        started = now;
        var fields = parse(url, "https://" + authHost + "/auth/v1/authorize");
        String provider = fields.get("provider");
        boolean microsoft = "azure".equals(provider);
        if (!(microsoft || "google".equals(provider))
                || fields.size() != (microsoft ? 5 : 4)
                || (microsoft && !"email".equals(fields.get("scopes")))
                || !(callback + "?state=" + state).equals(fields.get("redirect_to"))
                || !"s256".equals(fields.get("code_challenge_method"))
                || !fields.getOrDefault("code_challenge", "").matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException();
        }
    }

    // Ignore unrelated links. Only return a normalized code or generic cancellation.
    String consume(String url, long now) {
        if (consumed || now < started || now - started >= TIMEOUT_MS) return null;
        try {
            var fields = parse(url, callback);
            if (!state.equals(fields.get("state"))) return null;
            String code = fields.get("code");
            String target = callback + "?state=" + state;
            if (fields.containsKey("error") && code == null) {
                consumed = true;
                return target + "&error=access_denied";
            }
            if (fields.size() != 2 || code == null || !code.matches("[A-Za-z0-9._~-]{1,4096}")) return null;
            consumed = true;
            return target + "&code=" + code;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static Map<String, String> parse(String url, String endpoint) {
        if (url == null || url.length() > 8192 || !url.startsWith(endpoint + "?")) {
            throw new IllegalArgumentException();
        }
        URI uri = URI.create(url);
        if (uri.getRawFragment() != null) throw new IllegalArgumentException();
        var fields = new HashMap<String, String>();
        for (String parameter : uri.getRawQuery().split("&", -1)) {
            int split = parameter.indexOf('=');
            if (split < 1) throw new IllegalArgumentException();
            String name = parameter.substring(0, split);
            if (!name.matches("[a-z_]+") || fields.containsKey(name)) throw new IllegalArgumentException();
            try {
                fields.put(name, URLDecoder.decode(parameter.substring(split + 1), "UTF-8"));
            } catch (UnsupportedEncodingException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return fields;
    }
}
