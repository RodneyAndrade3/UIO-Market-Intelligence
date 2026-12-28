package ec.uio.audit;

import ec.uio.audit.application.RestoreGate;
import ec.uio.audit.application.RestoreGate.Backup;
import ec.uio.audit.application.RestoreGate.Reapplication;
import ec.uio.audit.application.RestoreGate.Verification;
import ec.uio.audit.application.RetentionCoordinator;
import ec.uio.audit.application.SuppressionJournal;
import ec.uio.audit.application.SuppressionJournal.Snapshot;
import ec.uio.audit.domain.Retention.Acknowledgement;
import ec.uio.audit.domain.Retention.Authorization;
import ec.uio.audit.domain.Retention.BackupExpiry;
import ec.uio.audit.domain.Retention.Owner;
import ec.uio.audit.domain.Retention.PurgeRequest;
import ec.uio.audit.domain.Retention.Scope;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static ec.uio.audit.domain.Environment.DEV;
import static ec.uio.audit.domain.Environment.QA;
import static ec.uio.audit.domain.Retention.Owner.MS_02;
import static ec.uio.audit.domain.Retention.Owner.MS_04;
import static ec.uio.audit.domain.Retention.Owner.MS_09;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetentionTest {
    private final TestClock clock = new TestClock();
    private final Instant now = clock.instant();
    private final Instant deadline = now.plusSeconds(10);
    private final Instant backupsExpire = now.plusSeconds(20);
    private final Instant suppressionExpires = now.plusSeconds(30);
    private final SuppressionJournal journal = new SuppressionJournal(DEV);
    private final RetentionCoordinator coordinator = new RetentionCoordinator(journal, clock);
    private final Scope scope = new Scope(DEV, UUID.randomUUID(), UUID.randomUUID(), 1);
    private final PurgeRequest request = new PurgeRequest(scope, deadline, Set.of(MS_02, MS_04));
    private final Backup backup = new Backup(UUID.randomUUID(), DEV, backupsExpire);
    private final RestoreGate gate = RestoreGate.begin(backup, journal, clock);

    private void plan(PurgeRequest command) {
        coordinator.plan(new Authorization(command, true, true, now, deadline), backupsExpire, suppressionExpires);
    }

    private Verification verified(Snapshot checkpoint) {
        return new Verification(gate.restoreId(), backup.backupId(), checkpoint, true, true, clock.instant(), deadline);
    }

    private void replay(Scope key, Owner owner) {
        gate.reapply(new Reapplication(gate.restoreId(), key, owner, clock.instant()));
    }

    @Test void rejectsMissingOwnersForeignScopeUnconfirmedFencesAndInsufficientCoverage() {
        assertThrows(IllegalArgumentException.class, () -> new PurgeRequest(scope, deadline, Set.of()));
        Scope foreign = new Scope(QA, scope.requestId(), scope.studyRef(), 1);
        assertThrows(IllegalArgumentException.class, () -> plan(new PurgeRequest(foreign, deadline, Set.of(MS_02))));
        for (var auth : Set.of(new Authorization(request, false, true, now, deadline),
                new Authorization(request, true, false, now, deadline),
                new Authorization(request, true, true, deadline, backupsExpire),
                new Authorization(request, true, true, now, now))) {
            assertThrows(SecurityException.class, () -> coordinator.plan(auth, backupsExpire, suppressionExpires));
        }
        assertThrows(IllegalArgumentException.class, () -> coordinator.plan(
                new Authorization(request, true, true, now, deadline), backupsExpire, backupsExpire));
        assertEquals(0, journal.snapshot().revision());
        assertThrows(IllegalStateException.class, () -> coordinator.status(scope));
    }

    @Test void onlyExactServiceReceiptsAndVerifiedBackupExpiryCompleteAPlan() {
        plan(request);
        plan(request);
        assertEquals(1, journal.snapshot().revision());
        assertThrows(IllegalStateException.class, () -> plan(new PurgeRequest(scope, deadline, Set.of(MS_02))));
        Scope wrongEpoch = new Scope(DEV, scope.requestId(), scope.studyRef(), 2);
        assertThrows(IllegalStateException.class, () -> coordinator.acknowledge(new Acknowledgement(wrongEpoch, MS_02, now)));
        assertThrows(IllegalArgumentException.class, () -> coordinator.acknowledge(new Acknowledgement(scope, MS_09, now)));
        assertThrows(IllegalArgumentException.class, () -> coordinator.acknowledge(new Acknowledgement(scope, MS_02, deadline)));
        var ack = new Acknowledgement(scope, MS_02, now);
        coordinator.acknowledge(ack);
        coordinator.acknowledge(ack);
        assertEquals(Set.of(MS_04), coordinator.status(scope).pending());
        assertThrows(IllegalArgumentException.class, () -> coordinator.confirmBackupExpiry(new BackupExpiry(scope, now)));
        var evidence = new BackupExpiry(scope, backupsExpire);
        assertThrows(IllegalArgumentException.class, () -> coordinator.confirmBackupExpiry(evidence));
        clock.advance(20);
        assertTrue(coordinator.status(scope).overdue());
        assertThrows(IllegalStateException.class, () -> coordinator.acknowledge(new Acknowledgement(scope, MS_02, deadline)));
        coordinator.acknowledge(new Acknowledgement(scope, MS_04, backupsExpire));
        assertFalse(coordinator.status(scope).complete());
        coordinator.confirmBackupExpiry(evidence);
        coordinator.confirmBackupExpiry(evidence);
        assertTrue(coordinator.status(scope).complete());
        assertTrue(coordinator.status(scope).overdue());
    }

    @Test void expiredCoverageBlocksOutstandingWorkAndRestoration() {
        plan(request);
        coordinator.acknowledge(new Acknowledgement(scope, MS_02, now));
        clock.advance(30);
        assertThrows(IllegalStateException.class, () -> coordinator.acknowledge(new Acknowledgement(scope, MS_04, now)));
        assertThrows(IllegalStateException.class, () -> coordinator.confirmBackupExpiry(new BackupExpiry(scope, backupsExpire)));
        assertThrows(IllegalStateException.class, () -> coordinator.status(scope));
        var later = new Backup(UUID.randomUUID(), DEV, clock.instant().plusSeconds(5));
        var isolated = RestoreGate.begin(later, journal, clock);
        assertThrows(IllegalArgumentException.class, () -> isolated.reapply(
                new Reapplication(isolated.restoreId(), scope, MS_02, clock.instant())));
        assertFalse(isolated.canResume(new Verification(isolated.restoreId(), later.backupId(), journal.snapshot(),
                true, true, clock.instant(), later.expiresAt())));
    }

    @Test void newerEpochFencesOldPlanWithoutRemovingSuppressionHistory() {
        plan(request);
        Scope next = new Scope(DEV, UUID.randomUUID(), scope.studyRef(), 2);
        plan(new PurgeRequest(next, deadline, Set.of(MS_04)));
        assertThrows(IllegalStateException.class, () -> plan(request));
        assertThrows(IllegalStateException.class, () -> coordinator.acknowledge(new Acknowledgement(scope, MS_02, now)));
        assertEquals(2, journal.snapshot().revision());
    }

    @Test void restoreRequiresTrustedFreshCheckpointEvenIfJournalIsEmpty() {
        UUID attempt = gate.restoreId();
        UUID id = backup.backupId();
        Snapshot empty = journal.snapshot();
        assertThrows(NullPointerException.class, () -> RestoreGate.begin(backup, null, clock));
        assertFalse(gate.canResume(null));
        assertFalse(gate.canResume(verified(null)));
        assertFalse(gate.canResume(verified(new SuppressionJournal(DEV).snapshot())));
        assertFalse(gate.canResume(new Verification(attempt, id, empty, false, true, now, deadline)));
        assertFalse(gate.canResume(new Verification(attempt, id, empty, true, false, now, deadline)));
        assertFalse(gate.canResume(new Verification(attempt, id, empty, true, true, now.minusSeconds(1), deadline)));
        assertFalse(gate.canResume(new Verification(attempt, id, empty, true, true, deadline, backupsExpire)));
        assertFalse(gate.canResume(new Verification(attempt, UUID.randomUUID(), empty, true, true, now, deadline)));
        assertFalse(gate.canResume(new Verification(UUID.randomUUID(), id, empty, true, true, now, deadline)));
        assertTrue(gate.canResume(verified(empty)));
        clock.advance(10);
        assertFalse(gate.canResume(verified(empty)));
        clock.advance(10);
        assertFalse(gate.canResume(new Verification(attempt, id, empty, true, true, clock.instant(), suppressionExpires)));
    }

    @Test void restoreRechecksJournalAfterConcurrentPurgesAndNeverReusesOtherAttempts() {
        Verification before = verified(journal.snapshot());
        plan(request);
        assertFalse(gate.canResume(before));
        assertThrows(IllegalArgumentException.class, () -> replay(scope, MS_09));
        assertThrows(IllegalArgumentException.class, () -> replay(new Scope(DEV, scope.requestId(), scope.studyRef(), 2), MS_02));
        assertThrows(IllegalArgumentException.class, () -> gate.reapply(new Reapplication(UUID.randomUUID(), scope, MS_02, now)));
        replay(scope, MS_02);
        replay(scope, MS_02);
        Verification first = verified(journal.snapshot());
        assertFalse(gate.canResume(first));
        replay(scope, MS_04);
        assertTrue(gate.canResume(first));
        var second = new Scope(DEV, UUID.randomUUID(), UUID.randomUUID(), 1);
        clock.advance(1);
        plan(new PurgeRequest(second, deadline, Set.of(MS_09)));
        assertThrows(IllegalArgumentException.class, () -> gate.reapply(
                new Reapplication(gate.restoreId(), second, MS_09, now)));
        assertFalse(gate.canResume(first));
        Verification pending = verified(journal.snapshot());
        assertFalse(gate.canResume(pending));
        clock.advance(1);
        replay(second, MS_09);
        assertFalse(gate.canResume(pending));
        assertTrue(gate.canResume(verified(journal.snapshot())));
        assertFalse(gate.canResume(verified(new Snapshot(first.checkpoint().journalId(), DEV, Map.of()))));
        var another = RestoreGate.begin(backup, journal, clock);
        assertFalse(another.canResume(verified(journal.snapshot())));
    }

    @Test void concurrentCommandsAndAcknowledgementsAreIdempotent() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var attempts = IntStream.range(0, 128).mapToObj(i -> pool.submit(() -> {
                plan(request);
                coordinator.acknowledge(new Acknowledgement(scope, i % 2 == 0 ? MS_02 : MS_04, now));
            })).toList();
            for (var attempt : attempts) attempt.get();
        }
        assertEquals(1, journal.snapshot().revision());
        assertTrue(coordinator.status(scope).pending().isEmpty());
        assertFalse(coordinator.status(scope).complete());
    }
}
