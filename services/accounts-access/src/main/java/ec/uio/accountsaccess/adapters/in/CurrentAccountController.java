package ec.uio.accountsaccess.adapters.in;

import ec.uio.accountsaccess.domain.Account;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CurrentAccountController {
    public record CurrentAccount(UUID accountId, Set<Account.Role> roles) {}

    @GetMapping("/api/v1/account")
    public ResponseEntity<CurrentAccount> current(@AuthenticationPrincipal Account account) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new CurrentAccount(account.id(), account.roles()));
    }
}
