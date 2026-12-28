package ec.uio.accountsaccess.adapters.in;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Approval;
import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Cut;
import ec.uio.accountsaccess.adapters.in.PrivateDownloads.Scope;
import ec.uio.contracts.reports.v1.ExpectedRevision;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PrivateDownloadsTest {
    private final Clock clock = mock(Clock.class);
    private final PrivateDownloads store = new PrivateDownloads(clock);
    private final Instant now = Instant.parse("2026-09-10T12:00:00Z");
    private final Scope scope = new Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    private final ByteString pdf = ByteString.copyFromUtf8("%PDF-1.4\nsynthetic");
    private final Approval approved = approval(scope);

    @BeforeEach void start() { when(clock.instant()).thenReturn(now); }
    @AfterEach void shutdown() { store.close(); }

    private static Approval approval(Scope scope) {
        return new Approval(scope, ExpectedRevision.newBuilder().setVersion(1)
                .setRevisionId(UUID.randomUUID().toString()).setDigest("a".repeat(64)).build(), new Cut(1, 0, 1));
    }

    private static void fails(Status.Code code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                failure -> assertThat(failure.getStatus().getCode()).isEqualTo(code));
    }

    @Test void rejectsForeignAccessRevocationReplayAndChangedScope() {
        var token = store.issue(approved, () -> pdf);
        var foreign = new Scope(UUID.randomUUID(), scope.study(), scope.report());
        store.revoke(token.ticket(), foreign);
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), foreign, 0));
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), new Scope(scope.owner(), UUID.randomUUID(), scope.report()), 0));
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), new Scope(scope.owner(), scope.study(), UUID.randomUUID()), 0));
        assertThat(store.authorize(token.ticket(), scope, 0)).isEqualTo(approved);
        store.revoke(token.ticket(), scope);
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), scope, 0));
    }

    @Test void expiresAtFiveMinutesEvenAfterRemoteAuthorizationStarted() {
        var token = store.issue(approved, () -> pdf);
        assertThat(token.expiresAt()).isEqualTo(now.plusSeconds(300));
        when(clock.instant()).thenReturn(now.plusSeconds(299));
        assertThat(store.authorize(token.ticket(), scope, 0)).isEqualTo(approved);
        when(clock.instant()).thenReturn(now.plusSeconds(300));
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), scope, 0));
    }

    @Test void takesOnlyTheNextBoundedBlockAndConsumesTheTicket() {
        var data = pdf.concat(ByteString.copyFrom(new byte[PrivateDownloads.BLOCK_SIZE]));
        var token = store.issue(approved, () -> data);
        assertThat(token.sha256()).matches("[0-9a-f]{64}");
        fails(Status.Code.FAILED_PRECONDITION, () -> store.take(token.ticket(), scope, 1));
        var first = store.take(token.ticket(), scope, 0);
        assertThat(first).hasSize(PrivateDownloads.BLOCK_SIZE);
        fails(Status.Code.FAILED_PRECONDITION, () -> store.take(token.ticket(), scope, 0));
        var last = store.take(token.ticket(), scope, first.length);
        assertThat(ByteString.copyFrom(first).concat(ByteString.copyFrom(last))).isEqualTo(data);
        fails(Status.Code.NOT_FOUND, () -> store.take(token.ticket(), scope, first.length));
    }

    @Test void enforcesPerOwnerAndGlobalLimitsIncludingReservationsAndReleasesOnFailure() {
        fails(Status.Code.FAILED_PRECONDITION, () -> store.issue(approved, () -> ByteString.EMPTY));
        fails(Status.Code.FAILED_PRECONDITION, () -> store.issue(approved,
                () -> pdf.concat(ByteString.copyFrom(new byte[PrivateDownloads.MAX_SIZE]))));
        var first = store.issue(approved, () -> pdf);
        store.issue(approved, () -> {
            fails(Status.Code.RESOURCE_EXHAUSTED, () -> store.issue(approved, () -> pdf));
            return pdf;
        });
        var other = approval(new Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
        store.issue(other, () -> pdf);
        store.issue(other, () -> pdf);
        var third = approval(new Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
        fails(Status.Code.RESOURCE_EXHAUSTED, () -> store.issue(third, () -> pdf));
        store.revoke(first.ticket(), scope);
        assertThat(store.issue(third, () -> pdf).size()).isEqualTo(pdf.size());
    }
}
