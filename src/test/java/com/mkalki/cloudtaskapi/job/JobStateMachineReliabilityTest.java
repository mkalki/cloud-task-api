package com.mkalki.cloudtaskapi.job;

import com.mkalki.cloudtaskapi.job.exception.IllegalJobTransitionException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static com.mkalki.cloudtaskapi.job.JobStatus.DEAD;
import static com.mkalki.cloudtaskapi.job.JobStatus.PENDING;
import static com.mkalki.cloudtaskapi.job.JobStatus.RUNNING;
import static com.mkalki.cloudtaskapi.job.JobStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The retry, reaper and admin-retry methods of the state machine. */
class JobStateMachineReliabilityTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-01T10:00:05Z");

    private final JobRepository repository = mock(JobRepository.class);
    private final JobStateMachine stateMachine = new JobStateMachine(repository);
    private final UUID id = UUID.randomUUID();

    @Test
    void theLegalTableAllowsARetryAndAnAdminRetryAndNothingElseOutOfDead() {
        assertThat(stateMachine.canTransition(RUNNING, PENDING)).isTrue();
        assertThat(stateMachine.canTransition(DEAD, PENDING)).isTrue();
        assertThat(stateMachine.canTransition(DEAD, RUNNING)).isFalse();
        assertThat(stateMachine.canTransition(DEAD, SUCCEEDED)).isFalse();
        assertThat(stateMachine.canTransition(PENDING, RUNNING)).isFalse();
    }

    @Test
    void aRetryIsFencedByAttemptAndWorkerAndSetsTheNewRunAt() {
        when(repository.updateRetryIfOwned(id, RUNNING, PENDING, 2, "w1", "boom", T1, T0)).thenReturn(1);

        assertThat(stateMachine.retryIfOwned(id, 2, "w1", "boom", T1, T0)).isTrue();
    }

    @Test
    void aFencedRetryMatchesNoRow() {
        when(repository.updateRetryIfOwned(id, RUNNING, PENDING, 1, "old", "boom", T1, T0)).thenReturn(0);

        assertThat(stateMachine.retryIfOwned(id, 1, "old", "boom", T1, T0)).isFalse();
    }

    @Test
    void theReaperMovesAnExpiredRunToPendingWithoutFinishedAt() {
        when(repository.updateStatusIfLeaseExpired(id, RUNNING, PENDING, 1, "w1", "lost", T1, T0, null)).thenReturn(1);

        assertThat(stateMachine.transitionIfLeaseExpired(id, 1, "w1", PENDING, "lost", T1, T0)).isTrue();
    }

    @Test
    void theReaperMovesAnExpiredRunToDeadWithFinishedAt() {
        when(repository.updateStatusIfLeaseExpired(id, RUNNING, DEAD, 3, "w1", "lost", T1, T0, T0)).thenReturn(1);

        assertThat(stateMachine.transitionIfLeaseExpired(id, 3, "w1", DEAD, "lost", T1, T0)).isTrue();
    }

    @Test
    void whenAnotherReaperWonTheUpdateChangesNoRow() {
        when(repository.updateStatusIfLeaseExpired(id, RUNNING, PENDING, 1, "w1", "lost", T1, T0, null)).thenReturn(0);

        assertThat(stateMachine.transitionIfLeaseExpired(id, 1, "w1", PENDING, "lost", T1, T0)).isFalse();
    }

    @Test
    void theReaperCanNeverMarkAJobSucceeded() {
        assertThatThrownBy(() -> stateMachine.transitionIfLeaseExpired(id, 1, "w1", SUCCEEDED, "x", T1, T0))
                .isInstanceOf(IllegalJobTransitionException.class);

        verifyNoInteractions(repository);
    }

    @Test
    void anAdminRetryReopensOnlyADeadRow() {
        when(repository.reopenIfCurrent(id, DEAD, PENDING, T0)).thenReturn(1);
        UUID other = UUID.randomUUID();
        when(repository.reopenIfCurrent(other, DEAD, PENDING, T0)).thenReturn(0);

        assertThat(stateMachine.reopen(id, T0)).isTrue();
        assertThat(stateMachine.reopen(other, T0)).isFalse();
    }
}
