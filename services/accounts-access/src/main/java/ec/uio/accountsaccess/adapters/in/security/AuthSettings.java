package ec.uio.accountsaccess.adapters.in.security;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("uio.auth")
public record AuthSettings(String issuer, String jwksUri, String audience, String algorithm) {
    public AuthSettings {
        requireSecureUri(issuer);
        requireSecureUri(jwksUri);
        if (audience == null || audience.isBlank()) throw new IllegalArgumentException("Auth audience is required");
        if (!"ES256".equals(algorithm) && !"RS256".equals(algorithm)) {
            throw new IllegalArgumentException("Auth algorithm must be ES256 or RS256");
        }
    }

    private static void requireSecureUri(String value) {
        URI uri = URI.create(value == null ? "" : value);
        boolean loopback = "127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost());
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !("https".equals(uri.getScheme())
                || (loopback && "http".equals(uri.getScheme())))) {
            throw new IllegalArgumentException("Auth URLs require HTTPS (HTTP only on loopback)");
        }
    }
}
