package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mkalki.cloudtaskapi.job.JobEventView;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class JobEventPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final JobRepository repository = mock(JobRepository.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final JobEventPublisher publisher =
            new JobEventPublisher(repository, redis, mapper, Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID jobId = UUID.randomUUID();
    private final UUID workflowId = UUID.randomUUID();

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private void jobExists(UUID workflow) {
        JobEventView view = mock(JobEventView.class);
        when(view.getId()).thenReturn(jobId);
        when(view.getWorkflowId()).thenReturn(workflow);
        when(view.getOwnerId()).thenReturn(42L);
        when(view.getType()).thenReturn("demo.work");
        when(view.getAttempt()).thenReturn(2);
        when(repository.findEventViewsByIdIn(List.of(jobId))).thenReturn(List.of(view));
    }

    @Test
    void outsideATransactionTheEventIsSentAtOnceWithOnlyTheAgreedFields() throws Exception {
        jobExists(null);

        publisher.publish(jobId, JobStatus.RUNNING);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(org.mockito.ArgumentMatchers.eq(RedisKeys.JOB_EVENTS), json.capture());
        JsonNode event = mapper.readTree(json.getValue());
        assertThat(event.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("jobId", "ownerId", "type", "status", "attempt", "ts");
        assertThat(event.get("jobId").asText()).isEqualTo(jobId.toString());
        assertThat(event.get("ownerId").asLong()).isEqualTo(42L);
        assertThat(event.get("status").asText()).isEqualTo("RUNNING");
        assertThat(event.get("attempt").asInt()).isEqualTo(2);
        assertThat(event.get("ts").asText()).isEqualTo("2026-12-01T10:00:00Z");
    }

    @Test
    void aWorkflowJobCarriesItsWorkflowId() throws Exception {
        jobExists(workflowId);

        publisher.publish(jobId, JobStatus.PENDING);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(anyString(), json.capture());
        assertThat(mapper.readTree(json.getValue()).get("workflowId").asText()).isEqualTo(workflowId.toString());
    }

    @Test
    void insideATransactionTheEventWaitsForTheCommit() {
        jobExists(null);
        TransactionSynchronizationManager.initSynchronization();

        publisher.publish(jobId, JobStatus.SUCCEEDED);
        verifyNoInteractions(redis);

        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
        verify(redis).convertAndSend(anyString(), anyString());
    }

    @Test
    void aRolledBackTransactionSendsNothing() {
        jobExists(null);
        TransactionSynchronizationManager.initSynchronization();

        publisher.publish(jobId, JobStatus.SUCCEEDED);

        // A rollback runs afterCompletion only; afterCommit is never called.
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        verifyNoInteractions(redis);
    }

    @Test
    void aRedisFailureIsLoggedAndNeverThrown() {
        jobExists(null);
        doThrow(new IllegalStateException("redis down")).when(redis).convertAndSend(anyString(), anyString());

        publisher.publish(jobId, JobStatus.RUNNING);

        verify(redis).convertAndSend(anyString(), anyString());
    }

    @Test
    void aDatabaseFailureWhileReadingTheJobIsLoggedAndNeverThrown() {
        when(repository.findEventViewsByIdIn(any())).thenThrow(new IllegalStateException("database down"));

        publisher.publish(jobId, JobStatus.RUNNING);

        verifyNoInteractions(redis);
    }

    @Test
    void noIdsMeansNoQueryAndNoEvent() {
        publisher.publishAll(List.of(), JobStatus.PENDING);

        verify(repository, never()).findEventViewsByIdIn(any());
        verifyNoInteractions(redis);
    }
}
