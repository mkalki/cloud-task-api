package com.mkalki.cloudtaskapi.job;

import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import com.mkalki.cloudtaskapi.metrics.JobMetrics;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The retry-or-dead decision, with the database and Redis replaced by mocks. */
class JobFailureServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:10Z");
    private static final Instant STARTED = Instant.parse("2026-12-01T10:00:00Z");

    /** Always draws the highest delay the ceiling allows, so the expected run_at is easy to compute. */
    private static final Random HIGHEST = new Random() {
        @Override
        public long nextLong(long bound) {
            return bound - 1;
        }
    };

    private final JobAttemptRepository attempts = mock(JobAttemptRepository.class);
    private final JobStateMachine stateMachine = mock(JobStateMachine.class);
    private final QueueService queue = mock(QueueService.class);
    private final JobEventPublisher events = mock(JobEventPublisher.class);
    // Standalone jobs only: the job repository mock answers Optional.empty() for the workflow id.
    private final JobFailureService service = new JobFailureService(
            attempts,
            mock(JobRepository.class),
            stateMachine,
            mock(WorkflowProgress.class),
            new RetryPolicy(Duration.ofSeconds(2), Duration.ofMinutes(5), HIGHEST),
            queue,
            Clock.fixed(NOW, ZoneOffset.UTC),
            mock(PlatformTransactionManager.class),
            events,
            new JobMetrics(new SimpleMeterRegistry(), new JobHandlerRegistry(List.of())));

    private final UUID id = UUID.randomUUID();

    private FailedRun run(int attempt, int maxAttempts) {
        return new FailedRun(id, "demo.work", attempt, maxAttempts, 7, "w1", STARTED);
    }

    @Test
    void aFailureWithAttemptsLeftIsRetriedWithTheBackoffOfTheFailedAttempt() {
        Instant runAt = NOW.plusSeconds(4);
        when(stateMachine.retryIfOwned(id, 2, "w1", "boom", runAt, NOW)).thenReturn(true);

        FailureResult result = service.recordFailure(run(2, 3), JobAttemptOutcome.FAILED, "boom", false);

        assertThat(result).isEqualTo(FailureResult.RETRY_SCHEDULED);
        verify(stateMachine).retryIfOwned(id, 2, "w1", "boom", runAt, NOW);
        // jobs:processing is left first, so the promoter does not drop a retry whose delay was 0.
        var order = inOrder(queue);
        order.verify(queue).release(id);
        order.verify(queue).enqueueScheduled(id, 7, runAt.toEpochMilli());
        ArgumentCaptor<JobAttempt> row = ArgumentCaptor.forClass(JobAttempt.class);
        verify(attempts).save(row.capture());
        assertThat(row.getValue().getOutcome()).isEqualTo(JobAttemptOutcome.FAILED);
        assertThat(row.getValue().getAttemptNo()).isEqualTo(2);
        assertThat(row.getValue().getDurationMs()).isEqualTo(10_000L);
    }

    @Test
    void theLastAttemptMakesTheJobDeadAndNeverTouchesTheScheduledQueue() {
        when(stateMachine.transitionIfOwned(id, 3, "w1", JobStatus.DEAD, "boom", NOW)).thenReturn(true);

        FailureResult result = service.recordFailure(run(3, 3), JobAttemptOutcome.FAILED, "boom", false);

        assertThat(result).isEqualTo(FailureResult.DEAD);
        verify(stateMachine, never()).retryIfOwned(any(), anyInt(), anyString(), any(), any(), any());
        verify(queue).release(id);
        verify(queue, never()).enqueueScheduled(any(), anyInt(), anyLong());
        verify(events).publish(id, JobStatus.DEAD);
    }

    @Test
    void aRetryPublishesPendingAndAFencedFailurePublishesNothing() {
        when(stateMachine.retryIfOwned(eq(id), eq(1), eq("w1"), any(), any(), eq(NOW))).thenReturn(true);
        service.recordFailure(run(1, 3), JobAttemptOutcome.FAILED, "boom", false);
        verify(events).publish(id, JobStatus.PENDING);

        UUID fenced = UUID.randomUUID();
        service.recordFailure(new FailedRun(fenced, "demo.work", 1, 3, 7, "w1", STARTED),
                JobAttemptOutcome.FAILED, "boom", false);
        verify(events, never()).publish(eq(fenced), any());
    }

    @Test
    void aSingleAttemptJobIsDeadAfterItsFirstFailure() {
        when(stateMachine.transitionIfOwned(id, 1, "w1", JobStatus.DEAD, "boom", NOW)).thenReturn(true);

        assertThat(service.recordFailure(run(1, 1), JobAttemptOutcome.FAILED, "boom", false))
                .isEqualTo(FailureResult.DEAD);
    }

    @Test
    void aPermanentFailureIsDeadEvenWithAttemptsLeft() {
        when(stateMachine.transitionIfOwned(id, 1, "w1", JobStatus.DEAD, "bad input", NOW)).thenReturn(true);

        FailureResult result = service.recordFailure(run(1, 5), JobAttemptOutcome.FAILED, "bad input", true);

        assertThat(result).isEqualTo(FailureResult.DEAD);
        verify(stateMachine, never()).retryIfOwned(any(), anyInt(), anyString(), any(), any(), any());
    }

    @Test
    void aTimeoutIsRetriedLikeAnyOtherFailureAndKeepsItsOutcome() {
        when(stateMachine.retryIfOwned(eq(id), eq(1), eq("w1"), any(), any(), eq(NOW))).thenReturn(true);

        service.recordFailure(run(1, 3), JobAttemptOutcome.TIMEOUT, "timed out", false);

        ArgumentCaptor<JobAttempt> row = ArgumentCaptor.forClass(JobAttempt.class);
        verify(attempts).save(row.capture());
        assertThat(row.getValue().getOutcome()).isEqualTo(JobAttemptOutcome.TIMEOUT);
    }

    @Test
    void aFencedFailureIsRecordedAsFencedAndTouchesNothingInRedis() {
        FailureResult result = service.recordFailure(run(1, 3), JobAttemptOutcome.FAILED, "boom", false);

        assertThat(result).isEqualTo(FailureResult.FENCED);
        ArgumentCaptor<JobAttempt> row = ArgumentCaptor.forClass(JobAttempt.class);
        verify(attempts).save(row.capture());
        assertThat(row.getValue().getOutcome()).isEqualTo(JobAttemptOutcome.FENCED);
        assertThat(row.getValue().getError()).contains("Result ignored (FAILED)");
        verifyNoInteractions(queue);
    }

    @Test
    void aRedisFailureAfterTheCommitDoesNotFailTheReport() {
        when(stateMachine.retryIfOwned(eq(id), eq(1), eq("w1"), any(), any(), eq(NOW))).thenReturn(true);
        doThrow(new IllegalStateException("redis down")).when(queue).enqueueScheduled(any(), anyInt(), anyLong());

        assertThat(service.recordFailure(run(1, 3), JobAttemptOutcome.FAILED, "boom", false))
                .isEqualTo(FailureResult.RETRY_SCHEDULED);
    }

    @Test
    void aLongErrorIsCutToFourKilobytesInTheJobAndInTheAttempt() {
        String longError = "x".repeat(10_000);
        String cut = "x".repeat(JobFailureService.MAX_ERROR_CHARS);
        when(stateMachine.retryIfOwned(eq(id), eq(1), eq("w1"), eq(cut), any(), eq(NOW))).thenReturn(true);

        service.recordFailure(run(1, 3), JobAttemptOutcome.FAILED, longError, false);

        ArgumentCaptor<JobAttempt> row = ArgumentCaptor.forClass(JobAttempt.class);
        verify(attempts).save(row.capture());
        assertThat(row.getValue().getError()).hasSize(4096);
    }
}
