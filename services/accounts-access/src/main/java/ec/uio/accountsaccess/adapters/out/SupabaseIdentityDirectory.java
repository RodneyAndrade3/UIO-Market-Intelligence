package ec.uio.accountsaccess.adapters.out;

import com.fasterxml.jackson.annotation.JsonProperty;
import ec.uio.accountsaccess.adapters.in.security.AuthSettings;
import ec.uio.accountsaccess.application.IdentityDirectory;
import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import ec.uio.accountsaccess.domain.ProviderIdentity;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

public final class SupabaseIdentityDirectory implements IdentityDirectory {
    private final AuthSettings settings;
    private final RestClient client;

    public SupabaseIdentityDirectory(AuthSettings settings) {
        this.settings = settings;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(3));
        client = RestClient.builder().requestFactory(factory).build();
    }

    // This response is authenticated by Supabase using the already locally verified
    // bearer. Neither email, browser metadata nor app_metadata.provider identifies
    // the identity used in a session (one Supabase user may have linked providers).
    private ProviderUser fetch(ExternalIdentity identity, String bearer) {
        try {
            var user = client.get().uri(settings.userUri())
                    .header("apikey", settings.publishableKey()).header("Authorization", "Bearer " + bearer)
                    .retrieve().onStatus(status -> status.value() != 200, (request, response) -> {
                        throw new ResolveAccount.AccountUnavailable();
                    }).body(ProviderUser.class);
            if (user == null || !identity.subject().equals(user.id()) || user.identities() == null
                    || user.identities().isEmpty()) throw new ResolveAccount.AccountUnavailable();
            return user;
        } catch (RuntimeException ignored) {
            throw new ResolveAccount.AccountUnavailable();
        }
    }

    public ProviderIdentity confirmedEmail(ExternalIdentity identity, String bearer) {
        var user = fetch(identity, bearer);
        if (user.confirmedAt() == null || user.email() == null || user.email().isBlank()
                || !Boolean.FALSE.equals(user.anonymous()) || user.identities().size() != 1) {
            throw new ResolveAccount.AccountUnavailable();
        }
        var source = user.identities().getFirst();
        if (source == null || !"email".equals(source.provider()) || source.id() == null
                || !identity.subject().equals(source.userId())) {
            throw new ResolveAccount.AccountUnavailable();
        }
        return new ProviderIdentity("email", source.id());
    }

    @Override
    public Set<ProviderIdentity> current(ExternalIdentity identity, String bearer) {
        var user = fetch(identity, bearer);
        try {
            var identities = new HashSet<ProviderIdentity>();
            for (var entry : user.identities()) {
                identities.add(new ProviderIdentity(entry.provider(), entry.id()));
            }
            if (identities.size() != user.identities().size()) throw new ResolveAccount.AccountUnavailable();
            return Set.copyOf(identities);
        } catch (RuntimeException ignored) {
            // Do not retain provider bodies, bearer headers or exceptions containing URLs.
            throw new ResolveAccount.AccountUnavailable();
        }
    }

    // Auth's JSON `id` is the provider subject, not auth.identities.id.
    // Only `identity_id` is the UUID approved through the administrative channel.
    private record ProviderUserIdentity(String provider, @JsonProperty("identity_id") UUID id,
                                        @JsonProperty("user_id") UUID userId) {}
    private record ProviderUser(UUID id, List<ProviderUserIdentity> identities, String email,
                                @JsonProperty("email_confirmed_at") java.time.Instant confirmedAt,
                                @JsonProperty("is_anonymous") Boolean anonymous) {}
}
