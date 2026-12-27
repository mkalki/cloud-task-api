package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.job.JobEventView;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Tells the API instances that a job changed status, through the Redis channel {@code job-events}. The scheduler,
 * the worker and the API all use it, and they are different JVMs, so a Spring application event could not reach
 * the API. No profile: every role publishes.
 *
 * <p>An event is sent only after the status change is committed. Called inside a transaction, the send waits for the
 * commit (and never happens on a rollback). Called outside one, the change is already committed, so it sends at once.
 * The job's owner, type and attempt are read when {@code publish} is called, inside the same transaction, so they
 * are the values of the change being announced.
 *
 * <p>Best effort by design (ADR 009): a Redis failure is logged and dropped, never thrown. PostgreSQL has the truth
 * and the browser re-reads it over REST whenever it (re)connects.
 */
@Component
public class JobEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(JobEventPublisher.class);

    private final JobRepository jobRepository;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public JobEventPublisher(
            JobRepository jobRepository,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.jobRepository = jobRepository;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** The job is now in {@code status}. */
    public void publish(UUID jobId, JobStatus status) {
        publishAll(List.of(jobId), status);
    }

    /** Every job in {@code ids} is now in {@code status}. The caller guarantees it. */
    public void publishAll(Collection<UUID> ids, JobStatus status) {
        if (ids.isEmpty()) {
            return;
        }
        List<JobEvent> events;
        try {
            events = jobRepository.findEventViewsByIdIn(ids).stream()
                    .map(view -> toEvent(view, status))
                    .toList();
        } catch (RuntimeException e) {
            log.warn("could not read jobs for events status={} count={}: {}", status, ids.size(), e.toString());
            return;
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send(events);
                }
            });
        } else {
            send(events);
        }
    }

    private JobEvent toEvent(JobEventView view, JobStatus status) {
        return new JobEvent(
                view.getId(), view.getWorkflowId(), view.getOwnerId(), view.getType(),
                status, view.getAttempt(), clock.instant());
    }

    private void send(List<JobEvent> events) {
        for (JobEvent event : events) {
            try {
                redis.convertAndSend(RedisKeys.JOB_EVENTS, objectMapper.writeValueAsString(event));
            } catch (JsonProcessingException | RuntimeException e) {
                log.warn("could not publish event jobId={} status={}: {}", event.jobId(), event.status(), e.toString());
            }
        }
    }
}
