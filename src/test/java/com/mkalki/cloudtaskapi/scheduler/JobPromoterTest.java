package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.QueueEntry;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobPromoterTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final QueueService queue = mock(QueueService.class);
    private final JobRepository repository = mock(JobRepository.class);
    private final JobStateMachine stateMachine = mock(JobStateMachine.class);
    private final JobEventPublisher events = mock(JobEventPublisher.class);
    private final JobPromoter promoter = new JobPromoter(
            queue, repository, stateMachine,
            new SchedulerProperties(true, Duration.ofSeconds(1), 100, Duration.ofSeconds(60), 500,
                    Duration.ofSeconds(5), 100),
            Clock.fixed(NOW, ZoneOffset.UTC),
            events);

    @Test
    void aFailureOnOneJobDoesNotStopTheOthers() {
        UUID broken = UUID.randomUUID();
        UUID fine = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(broken, fine));
        when(stateMachine.transitionIf(eq(broken), any(), any(), any()))
                .thenThrow(new IllegalStateException("database unavailable"));
        when(stateMachine.transitionIf(fine, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(true);

        assertThat(promoter.promoteDue()).containsExactly(fine);

        verify(queue, never()).remove(any());
        verify(events).publish(fine, JobStatus.QUEUED);
        verify(events, never()).publish(eq(broken), any());
    }

    @Test
    void noEventIsPublishedWhenTheConditionalUpdateChangesNoRow() {
        UUID id = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(id));
        when(stateMachine.transitionIf(id, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(false);
        when(repository.findStatusById(id)).thenReturn(Optional.of(JobStatus.QUEUED));

        promoter.promoteDue();

        verify(events, never()).publish(any(), any());
    }

    @Test
    void aCancelledJobIsRemovedFromRedis() {
        UUID id = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(id));
        when(stateMachine.transitionIf(id, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(false);
        when(repository.findStatusById(id)).thenReturn(Optional.of(JobStatus.CANCELLED));

        assertThat(promoter.promoteDue()).isEmpty();

        verify(queue).remove(id);
    }

    @Test
    void aJobWithoutARowIsRemovedFromRedis() {
        UUID id = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(id));
        when(stateMachine.transitionIf(id, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(false);
        when(repository.findStatusById(id)).thenReturn(Optional.empty());

        promoter.promoteDue();

        verify(queue).remove(id);
    }

    @Test
    void everyJobThisRunQueuedIsOfferedToReadyAgainAfterTheBatch() {
        UUID queued = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(queued, cancelled));
        when(stateMachine.transitionIf(queued, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(true);
        when(stateMachine.transitionIf(cancelled, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(false);
        when(repository.findStatusById(cancelled)).thenReturn(Optional.of(JobStatus.CANCELLED));
        QueueEntry entry = mock(QueueEntry.class);
        when(entry.getId()).thenReturn(queued);
        when(entry.getPriority()).thenReturn(7);
        when(entry.getRunAt()).thenReturn(NOW.minusSeconds(5));
        when(repository.findByIdInAndStatus(List.of(queued), JobStatus.QUEUED)).thenReturn(List.of(entry));

        assertThat(promoter.promoteDue()).containsExactly(queued);

        verify(queue).enqueueReady(queued, 7, NOW.minusSeconds(5).toEpochMilli());
        verify(queue, never()).enqueueReady(eq(cancelled), anyInt(), anyLong());
    }

    @Test
    void aRunThatQueuedNothingDoesNotReadTheJobsAgain() {
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of());

        assertThat(promoter.promoteDue()).isEmpty();

        verify(repository, never()).findByIdInAndStatus(any(), any());
    }

    @Test
    void anAlreadyQueuedJobStaysInRedis() {
        UUID id = UUID.randomUUID();
        when(queue.promoteDue(NOW.toEpochMilli(), 100)).thenReturn(List.of(id));
        when(stateMachine.transitionIf(id, JobStatus.PENDING, JobStatus.QUEUED, NOW)).thenReturn(false);
        when(repository.findStatusById(id)).thenReturn(Optional.of(JobStatus.QUEUED));

        assertThat(promoter.promoteDue()).isEmpty();

        verify(queue, never()).remove(any());
    }
}
