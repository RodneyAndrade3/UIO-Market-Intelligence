package ec.uio.accountsaccess.adapters.in.security;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import ec.uio.accountsaccess.application.AccountRepository;
import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.application.CheckIdentityApproval;
import ec.uio.accountsaccess.application.IdentityApprovalRepository;
import ec.uio.accountsaccess.adapters.out.SupabaseIdentityDirectory;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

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
        var decoder = NimbusJwtDecoder.withJwkSource(jwkSource(settings))
                .jwsAlgorithms(algorithms -> {
                    algorithms.clear();
                    algorithms.add(SignatureAlgorithm.from(settings.algorithm()));
                }).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtIssuerValidator(settings.issuer()), new JwtTimestampValidator(Duration.ZERO),
                jwt -> validateClaims(jwt, settings)));
        return decoder;
    }

    private JWKSource<SecurityContext> jwkSource(AuthSettings settings) {
        try {
            return JWKSourceBuilder.<SecurityContext>create(URI.create(settings.jwksUri()).toURL(),
                    new DefaultResourceRetriever(3000, 3000, 1024 * 1024))
                    .refreshAheadCache(false).rateLimited(false).retrying(false).outageTolerant(false).build();
        } catch (MalformedURLException error) {
            throw new IllegalArgumentException("Invalid JWKS URI", error);
        }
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

    // Only this POST may authenticate a verified JWT before the local account exists.
    @Bean
    @org.springframework.core.annotation.Order(1)
    @Conditional(EnrollmentSettings.Enabled.class)
    SecurityFilterChain enrollmentChain(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/v1/account/enrollment")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.POST, "/api/v1/account/enrollment")
                        .authenticated().anyRequest().denyAll())
                .oauth2ResourceServer(resource -> resource.jwt(org.springframework.security.config.Customizer.withDefaults()))
                .build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ResolveAccount accounts, CheckIdentityApproval approvals) throws Exception {
        http.csrf(csrf -> csrf.disable()) // Explicit bearer/HMAC headers; no cookie/session authentication.
                .logout(logout -> logout.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/readiness",
                                "/actuator/health/liveness").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/public/surveys/form",
                                "/api/v1/public/surveys/responses").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/surveys",
                                "/api/v1/studies/*/surveys/**").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/studies/*/surveys",
                                "/api/v1/studies/*/surveys/**").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/reports/last",
                                "/api/v1/studies/*/reports/*/versions/*").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/studies/*/reports",
                                "/api/v1/studies/*/reports/*/edit", "/api/v1/studies/*/reports/*/review",
                                "/api/v1/studies/*/reports/*/export", "/api/v1/studies/*/reports/*/download",
                                "/api/v1/studies/*/reports/*/revoke").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/analysis/gaps").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/studies/*/analysis/gaps/assess",
                                "/api/v1/studies/*/analysis/gaps/decisions").hasRole("STUDY_OWNER")
                        .requestMatchers("/api/v1/studies/*/evidence/**").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/audit/access", "/api/v1/audit/events/*").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/account", "/openapi.yaml").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/studies").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/prices",
                                "/api/v1/studies/*/prices/compare").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/suppliers",
                                "/api/v1/studies/*/suppliers/*").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/studies/*/geography/**").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/studies/*/geography/**").hasRole("STUDY_OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/notification-outcomes").permitAll()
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
