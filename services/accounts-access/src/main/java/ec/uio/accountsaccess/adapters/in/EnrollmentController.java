package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.adapters.in.security.AuthSettings;
import ec.uio.accountsaccess.adapters.out.OwnerEnrollment;
import ec.uio.accountsaccess.adapters.out.SupabaseIdentityDirectory;
import ec.uio.accountsaccess.application.ResolveAccount;
import ec.uio.accountsaccess.domain.ExternalIdentity;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "uio.auth.email-enrollment", havingValue = "true")
public class EnrollmentController {
    private final SupabaseIdentityDirectory directory;
    private final OwnerEnrollment enrollment;

    public EnrollmentController(AuthSettings settings, OwnerEnrollment enrollment) {
        this.directory = new SupabaseIdentityDirectory(settings);
        this.enrollment = enrollment;
    }

    @PostMapping("/api/v1/account/enrollment")
    public ResponseEntity<Void> enroll(@AuthenticationPrincipal Jwt token) {
        var identity = new ExternalIdentity(token.getIssuer().toString(), UUID.fromString(token.getSubject()));
        try {
            enrollment.enroll(identity, directory.confirmedEmail(identity, token.getTokenValue()));
            return ResponseEntity.noContent().build();
        } catch (ResolveAccount.AccountUnavailable | DataIntegrityViolationException rejected) {
            return ResponseEntity.status(403).build();
        }
    }
}
