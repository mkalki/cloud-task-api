package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.FailedRun;
import com.mkalki.cloudtaskapi.job.FailureResult;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.JobFailureService;
import com.mkalki.cloudtaskapi.job.JobMdc;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;
import com.mkalki.cloudtaskapi.queue.QueueService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs one claimed job: the handler in a Future, the lease renewal on a timer, then the fenced result.
 *
 * <p>Timeouts and lost leases use {@code Future.cancel(true)}, which only interrupts. A handler that
 * ignores interrupts keeps running and cannot be killed from Java. The lease then expires (the
 * database row stops being renewed) and the reaper of F4 takes the job over; the late result of the
 * old run is rejected by the fence.
 *
 * <p>A success is written by {@link JobRunService}. Every failure goes to {@link JobFailureService}, which
 * decides between a retry and DEAD in one place.
 */
class JobAttemptRunner {

    private static final Logger log = LoggerFactory.getLogger(JobAttemptRunner.class);

    private final String workerId;
    private final WorkerProperties properties;
    private final QueueService queueService;
    private final JobRunService runService;
    private final JobFailureService failureService;
    private final JobRepository jobRepository;
    private final JobHandlerRegistry registry;
    private final Clock clock;
    private final ExecutorService handlerPool;
    private final ScheduledExecutorService leaseTimer;

    JobAttemptRunner(
            String workerId,
            WorkerProperties properties,
            QueueService queueService,
            JobRunService runService,
            JobFailureService failureService,
            JobRepository jobRepository,
            JobHandlerRegistry registry,
            Clock clock,
            ExecutorService handlerPool,
            ScheduledExecutorService leaseTimer
    ) {
        this.workerId = workerId;
        this.properties = properties;
        this.queueService = queueService;
        this.runService = runService;
        this.failureService = failureService;
        this.jobRepository = jobRepository;
        this.registry = registry;
        this.clock = clock;
        this.handlerPool = handlerPool;
        this.leaseTimer = leaseTimer;
    }

    void run(ClaimedJob job) {
        // DEBUG: the RUNNING transition already has its INFO line ("job claimed" in Worker).
        log.debug("job running jobId={} type={} attempt={} workerId={}",
                job.id(), job.type(), job.attempt(), workerId);

        JobHandler handler = registry.find(job.type()).orElse(null);
        if (handler == null) {
            // Retrying cannot create a handler.
            report(job, new Result(JobAttemptOutcome.FAILED,
                    "No handler is registered for job type " + job.type(), true));
            return;
        }

        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean leaseLost = new AtomicBoolean();
        JobContext context = new JobContext(
                job.id(), job.ownerId(), job.type(), job.attempt(), job.payload(), cancelled::get);

        // The handler and the lease renewal run on other threads; the MDC is per thread, so each opens its own block.
        Future<?> future = handlerPool.submit(() -> {
            try (JobMdc ignored = JobMdc.put(job.id(), job.attempt(), workerId)) {
                handler.handle(context);
            }
            return null;
        });

        long interval = properties.renewIntervalMs();
        ScheduledFuture<?> renewal = leaseTimer.scheduleWithFixedDelay(() -> {
            try (JobMdc ignored = JobMdc.put(job.id(), job.attempt(), workerId)) {
                renewLease(job, future, leaseLost, cancelled);
            }
        }, interval, interval, TimeUnit.MILLISECONDS);

        Result result;
        try {
            future.get(job.timeoutSeconds(), TimeUnit.SECONDS);
            result = new Result(JobAttemptOutcome.SUCCEEDED, null, false);
        } catch (TimeoutException e) {
            cancelled.set(true);
            future.cancel(true);
            result = new Result(JobAttemptOutcome.TIMEOUT,
                    "Handler timed out after " + job.timeoutSeconds() + " seconds", false);
        } catch (ExecutionException e) {
            result = new Result(JobAttemptOutcome.FAILED, describe(e.getCause()),
                    e.getCause() instanceof PermanentJobFailure);
        } catch (CancellationException e) {
            // The lease renewal cancelled the handler because the lease is lost.
            stopped(job, leaseLost.get());
            return;
        } catch (InterruptedException e) {
            // This thread was interrupted: the worker is shutting down. No result is reported.
            cancelled.set(true);
            future.cancel(true);
            Thread.currentThread().interrupt();
            log.warn("job interrupted by worker shutdown, its lease will expire jobId={} type={} attempt={} workerId={}",
                    job.id(), job.type(), job.attempt(), workerId);
            return;
        } finally {
            renewal.cancel(false);
        }

        report(job, result);
    }

    /**
     * Extends the lease in Redis and in PostgreSQL. If either says the job is no longer ours,
     * the handler is interrupted and no result will be reported.
     */
    private void renewLease(ClaimedJob job, Future<?> future, AtomicBoolean leaseLost, AtomicBoolean cancelled) {
        if (future.isDone()) {
            return;
        }
        try {
            boolean inRedis = queueService.renewLease(job.id(), clock.millis() + properties.leaseMs());
            boolean inDatabase = runService.renewLease(job, properties.leaseMs());
            if (inRedis && inDatabase) {
                return;
            }
            log.warn("lease lost jobId={} type={} attempt={} workerId={} inRedis={} inDatabase={}",
                    job.id(), job.type(), job.attempt(), workerId, inRedis, inDatabase);
            leaseLost.set(true);
            cancelled.set(true);
            future.cancel(true);
        } catch (RuntimeException e) {
            // A Redis or database blip. The next tick tries again; if the lease really expires, the fence protects us.
            log.warn("lease renewal failed, will retry jobId={} workerId={}: {}", job.id(), workerId, e.toString());
        }
    }

    private void stopped(ClaimedJob job, boolean leaseLost) {
        if (!leaseLost) {
            log.info("job stopped without a result jobId={} type={} attempt={} workerId={}",
                    job.id(), job.type(), job.attempt(), workerId);
            return;
        }
        try {
            runService.recordLostLease(job);
            log.warn("job lost its lease, no result reported jobId={} type={} attempt={} workerId={}",
                    job.id(), job.type(), job.attempt(), workerId);
            releaseIfFinished(job.id());
        } catch (RuntimeException e) {
            log.error("could not record lost lease jobId={} workerId={}: {}", job.id(), workerId, e.toString());
        }
    }

    private void report(ClaimedJob job, Result result) {
        try {
            if (result.outcome() == JobAttemptOutcome.SUCCEEDED) {
                reportSuccess(job);
            } else {
                reportFailure(job, result);
            }
        } catch (RuntimeException e) {
            // The job stays RUNNING; its lease expires and the reaper recovers it.
            log.error("could not record result jobId={} type={} attempt={} workerId={}: {}",
                    job.id(), job.type(), job.attempt(), workerId, e.toString());
        }
    }

    private void reportSuccess(ClaimedJob job) {
        if (runService.succeed(job)) {
            log.info("job finished jobId={} type={} attempt={} workerId={} status={} outcome={}",
                    job.id(), job.type(), job.attempt(), workerId, JobStatus.SUCCEEDED, JobAttemptOutcome.SUCCEEDED);
            release(job.id());
        } else {
            log.warn("fenced result ignored jobId={} type={} attempt={} workerId={} outcome={}",
                    job.id(), job.type(), job.attempt(), workerId, JobAttemptOutcome.SUCCEEDED);
            releaseIfFinished(job.id());
        }
    }

    /** The failure service writes the fenced update and the Redis side. A fenced result is cleaned up here. */
    private void reportFailure(ClaimedJob job, Result result) {
        FailedRun run = new FailedRun(
                job.id(), job.type(), job.attempt(), job.maxAttempts(), job.priority(), workerId, job.startedAt());
        FailureResult outcome = failureService.recordFailure(run, result.outcome(), result.error(), result.permanent());
        if (outcome == FailureResult.FENCED) {
            releaseIfFinished(job.id());
        }
    }

    /**
     * After a fenced result another run may legitimately hold this job in jobs:processing, so the
     * entry is only removed when the row is finished (for example cancelled) or gone.
     */
    private void releaseIfFinished(UUID id) {
        Optional<JobStatus> status = jobRepository.findStatusById(id);
        if (status.isEmpty() || status.get().isTerminal()) {
            release(id);
        }
    }

    private void release(UUID id) {
        try {
            queueService.release(id);
        } catch (RuntimeException e) {
            log.warn("could not remove jobId={} from jobs:processing, the reaper will: {}", id, e.toString());
        }
    }

    private static String describe(Throwable cause) {
        if (cause == null) {
            return "Unknown error";
        }
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /** SUCCEEDED, or the outcome to store on a failed attempt. {@code permanent} skips the retries. */
    private record Result(JobAttemptOutcome outcome, String error, boolean permanent) {
    }
}
