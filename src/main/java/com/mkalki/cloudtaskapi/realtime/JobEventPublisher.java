package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.job.JobEventView;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tells the API instances that a job changed status, through the Redis channel {@code job-events}. The scheduler,
 * the worker and the API all use it, and they are different JVMs, so a Spring application event could not reach
 * the API. No profile: every role publishes.
 *
 * <p>An event is sent only after the status change is committed. Called inside a transaction, the send waits for the
 * commit (and never happens on a rollback). Called outside one, the change is already committed, so it is sent at
 * once. The job's owner, type and attempt are read when {@code publish} is called, inside the same transaction, so
 * they are the values of the change being announced.
 *
 * <p>Best effort by design (ADR 009), and never in the way of a job transition:
 * <ul>
 *   <li>The Redis send runs on one background thread with a queue of {@value #QUEUE_CAPACITY} events. The caller
 *       (a worker thread, the promoter, a REST request) only enqueues, so a slow or dead Redis cannot hold it up.
 *       A full queue drops the event.</li>
 *   <li>After a failed send, events are dropped for {@link #PAUSE_AFTER_FAILURE} instead of each one waiting for the
 *       Redis timeout.</li>
 *   <li>A crash after the commit loses the queued events. That is a lost hint, not lost data: PostgreSQL has the
 *       status, and the dashboard re-reads it over REST on (re)connect and every 30 seconds.</li>
 * </ul>
 */
@Component
public class JobEventPublisher {

    static final int QUEUE_CAPACITY = 10_000;
    static final Duration PAUSE_AFTER_FAILURE = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(JobEventPublisher.class);

    private final JobRepository jobRepository;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Executor sender;

    /** Only the sender thread reads and writes it. */
    private Instant pausedUntil = Instant.MIN;

    @Autowired
    public JobEventPublisher(
            JobRepository jobRepository,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(jobRepository, redis, objectMapper, clock, newSenderThread());
    }

    /** For tests, which pass an executor that runs the send on the calling thread. */
    JobEventPublisher(
            JobRepository jobRepository,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            Clock clock,
            Executor sender
    ) {
        this.jobRepository = jobRepository;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sender = sender;
    }

    private static ExecutorService newSenderThread() {
        return new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "job-event-sender");
                    thread.setDaemon(true);
                    return thread;
                },
                (task, executor) -> {
                    throw new RejectedExecutionException("job event queue is full or shut down");
                });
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
                    enqueue(events);
                }
            });
        } else {
            enqueue(events);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (sender instanceof ExecutorService executor) {
            executor.shutdown();
            // A short wait so the last events of a clean shutdown still go out; whatever is left is dropped.
            executor.awaitTermination(1, TimeUnit.SECONDS);
        }
    }

    private JobEvent toEvent(JobEventView view, JobStatus status) {
        return new JobEvent(
                view.getId(), view.getWorkflowId(), view.getOwnerId(), view.getType(),
                status, view.getAttempt(), clock.instant());
    }

    private void enqueue(List<JobEvent> events) {
        for (JobEvent event : events) {
            try {
                sender.execute(() -> send(event));
            } catch (RejectedExecutionException e) {
                log.warn("dropped event jobId={} status={}: {}", event.jobId(), event.status(), e.getMessage());
            }
        }
    }

    private void send(JobEvent event) {
        Instant now = clock.instant();
        if (now.isBefore(pausedUntil)) {
            log.debug("dropped event jobId={} status={}: Redis failed recently", event.jobId(), event.status());
            return;
        }
        try {
            redis.convertAndSend(RedisKeys.JOB_EVENTS, objectMapper.writeValueAsString(event));
        } catch (JsonProcessingException e) {
            log.warn("could not serialize event jobId={} status={}: {}", event.jobId(), event.status(), e.toString());
        } catch (RuntimeException e) {
            pausedUntil = now.plus(PAUSE_AFTER_FAILURE);
            log.warn("could not publish event jobId={} status={}, dropping events for {} s: {}",
                    event.jobId(), event.status(), PAUSE_AFTER_FAILURE.toSeconds(), e.toString());
        }
    }
}
