package ec.uio.accountsaccess.adapters.in.security;

import ec.uio.accountsaccess.application.AccountRepository;
import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.application.CheckIdentityApproval;
import ec.uio.accountsaccess.application.IdentityApprovalRepository;
import ec.uio.accountsaccess.adapters.out.SupabaseIdentityDirectory;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

@Configuration
@EnableConfigurationProperties(AuthSettings.class)
public class SecurityConfiguration {
    @Bean
    ResolveAccount resolveAccount(AccountRepository repository) { return new ResolveAccount(repository); }

    @Bean
    CheckIdentityApproval checkIdentityApproval(IdentityApprovalRepository repository, AuthSettings settings) {
        return new CheckIdentityApproval(repository, new SupabaseIdentityDirectory(settings));
    }

    @Bean
    public JwtDecoder jwtDecoder(AuthSettings settings) {
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(3000);
        requestFactory.setReadTimeout(3000);
        var decoder = NimbusJwtDecoder.withJwkSetUri(settings.jwksUri())
                .restOperations(new RestTemplate(requestFactory))
                .jwsAlgorithms(algorithms -> {
                    algorithms.clear();
                    algorithms.add(SignatureAlgorithm.from(settings.algorithm()));
                }).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtIssuerValidator(settings.issuer()), new JwtTimestampValidator(Duration.ZERO),
                jwt -> validateClaims(jwt, settings)));
        return decoder;
    }

    private OAuth2TokenValidatorResult validateClaims(Jwt jwt, AuthSettings settings) {
        try {
            Instant issued = jwt.getIssuedAt();
            Instant expires = jwt.getExpiresAt();
            String subject = jwt.getSubject();
            boolean valid = issued != null && expires != null && expires.isAfter(issued)
                    && !issued.isAfter(Instant.now())
                    && Duration.between(issued, expires).compareTo(Duration.ofMinutes(15)) <= 0
                    && jwt.getAudience().contains(settings.audience())
                    && subject != null && UUID.fromString(subject).toString().equalsIgnoreCase(subject)
                    && "authenticated".equals(jwt.getClaimAsString("role"))
                    && !Boolean.TRUE.equals(jwt.getClaimAsBoolean("is_anonymous"));
            if (valid) return OAuth2TokenValidatorResult.success();
        } catch (RuntimeException ignored) {
            // Never include claims, tokens or provider error detail in responses/logs.
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Invalid session", null));
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ResolveAccount accounts, CheckIdentityApproval approvals) throws Exception {
        http.csrf(csrf -> csrf.disable()) // Bearer headers only; no cookie/session authentication.
                .logout(logout -> logout.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/readiness",
                                "/actuator/health/liveness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/account").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt.jwtAuthenticationConverter(token -> {
                    try {
                        var identity = new ExternalIdentity(token.getIssuer().toString(), UUID.fromString(token.getSubject()));
                        var account = accounts.resolve(identity);
                        approvals.check(identity, token.getTokenValue());
                        return new AccountAuthentication(account);
                    } catch (ResolveAccount.AccountUnavailable error) {
                        throw new OAuth2AuthenticationException(new OAuth2Error("invalid_token", "Invalid session", null));
                    }
                })));
        return http.build();
    }
}
