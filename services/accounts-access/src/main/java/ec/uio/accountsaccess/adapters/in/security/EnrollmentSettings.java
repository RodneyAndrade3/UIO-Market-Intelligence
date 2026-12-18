package ec.uio.accountsaccess.adapters.in.security;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

public record EnrollmentSettings(boolean emailEnabled, boolean googleEnabled, boolean microsoftEnabled, Instant since) {
    public static EnrollmentSettings from(Environment environment) {
        return new EnrollmentSettings(
                "true".equalsIgnoreCase(environment.getProperty("uio.auth.email-enrollment")),
                "true".equalsIgnoreCase(environment.getProperty("uio.auth.google-enrollment")),
                "true".equalsIgnoreCase(environment.getProperty("uio.auth.microsoft-enrollment")),
                cutoff(environment.getProperty("uio.auth.enrollment-since")));
    }

    private static Instant cutoff(String value) {
        if (value == null || !value.endsWith("Z")) return null;
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException invalid) {
            // Fail closed for social enrollment without disabling approved sign-in.
            return null;
        }
    }

    public static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var settings = from(context.getEnvironment());
            return settings.emailEnabled() || settings.googleEnabled() || settings.microsoftEnabled();
        }
    }
}
