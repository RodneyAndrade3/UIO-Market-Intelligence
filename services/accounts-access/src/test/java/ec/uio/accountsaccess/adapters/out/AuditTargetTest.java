package ec.uio.accountsaccess.adapters.out;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditTargetTest {
    @Test void bindsEachEnvironmentToItsEndpoint() {
        String host = "audit-retention.uio-qa.internal";
        assertThat(AuditTarget.resolve("local", "127.0.0.1", 9010)).isEqualTo(AuditTarget.LOCAL);
        assertThat(AuditTarget.resolve("qa", host, 9091)).isEqualTo(AuditTarget.QA);
        assertThatThrownBy(() -> AuditTarget.resolve("local", host, 9091)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditTarget.resolve("qa", "127.0.0.1", 9091)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditTarget.resolve("qa", host, 9090)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditTarget.resolve("prod", host, 9091)).isInstanceOf(IllegalArgumentException.class);
    }
}
