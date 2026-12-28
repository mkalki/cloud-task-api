package com.mkalki.cloudtaskapi.job;

import com.mkalki.cloudtaskapi.metrics.JobMetrics;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The only place that decides what happens to a job whose run failed: retry later or DEAD.
 * Two callers: a worker reporting a failed run ({@link #recordFailure}) and the reaper recovering a job whose
 * worker vanished ({@link #recoverLostJob}). Both end in a fenced SQL update through {@link JobStateMachine},
 * and the attempt row commits in the same transaction as that update.
 *
 * <p>Rule: a permanent failure, or an attempt number that reached max_attempts, makes the job DEAD (the DLQ is
 * the DEAD status in PostgreSQL). Otherwise the job goes back to PENDING with
 * {@code run_at = now + RetryPolicy.delay(attempt)}.
 *
 * <p>Redis comes last and is best effort: the row is the truth, and a missed Redis call is repaired by the
 * queue reconciler (a PENDING row that is not in jobs:scheduled is added again).
 */
@Service
public class JobFailureService {

    private static final Logger log = LoggerFactory.getLogger(JobFailureService.class);

    /** last_error and the error of an attempt are cut to this many characters. */
    public static final int MAX_ERROR_CHARS = 4096;

    private final JobAttemptRepository attemptRepository;
    private final JobRepository jobRepository;
    private final JobStateMachine stateMachine;
    private final WorkflowProgress workflowProgress;
    private final RetryPolicy retryPolicy;
    private final QueueService queueService;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JobEventPublisher eventPublisher;
    private final JobMetrics metrics;

    public JobFailureService(
            JobAttemptRepository attemptRepository,
            JobRepository jobRepository,
            JobStateMachine stateMachine,
            WorkflowProgress workflowProgress,
            RetryPolicy retryPolicy,
            QueueService queueService,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JobEventPublisher eventPublisher,
            JobMetrics metrics
    ) {
        this.eventPublisher = eventPublisher;
        this.metrics = metrics;
        this.attemptRepository = attemptRepository;
        this.jobRepository = jobRepository;
        this.stateMachine = stateMachine;
        this.workflowProgress = workflowProgress;
        this.retryPolicy = retryPolicy;
        this.queueService = queueService;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * A worker reports a failed run. If the job still belongs to this run, it becomes PENDING (retry) or DEAD
     * and the attempt is stored with {@code outcome}. If not (cancelled, or taken over after the lease expired),
     * nothing changes except a FENCED attempt row, and the job is never retried.
     *
     * @param outcome   FAILED or TIMEOUT, stored on the attempt when the result is accepted
     * @param permanent true when retrying cannot help (see PermanentJobFailure)
     */
    public FailureResult recordFailure(FailedRun run, JobAttemptOutcome outcome, String error, boolean permanent) {
        Instant now = clock.instant();
        String storedError = truncate(error);
        boolean dead = permanent || run.attempt() >= run.maxAttempts();
        Instant retryAt = dead ? null : now.plus(retryPolicy.delay(run.attempt()));

        FailureResult result = transactionTemplate.execute(status -> {
            // A DEAD job of a workflow changes its descendants too: lock the workflow first (WorkflowProgress.lock).
            Optional<UUID> workflowId = dead ? jobRepository.findWorkflowIdById(run.jobId()) : Optional.empty();
            workflowId.ifPresent(workflowProgress::lock);

            boolean accepted = dead
                    ? stateMachine.transitionIfOwned(
                            run.jobId(), run.attempt(), run.workerId(), JobStatus.DEAD, storedError, now)
                    : stateMachine.retryIfOwned(
                            run.jobId(), run.attempt(), run.workerId(), storedError, retryAt, now);
            if (!accepted) {
                String ignored = "Result ignored (" + outcome + ")" + (storedError == null ? "" : ": " + storedError);
                attemptRepository.save(attemptRow(run, now, JobAttemptOutcome.FENCED, truncate(ignored)));
                return FailureResult.FENCED;
            }
            attemptRepository.save(attemptRow(run, now, outcome, storedError));
            // Sent after the transaction commits, and never when it rolls back.
            eventPublisher.publish(run.jobId(), dead ? JobStatus.DEAD : JobStatus.PENDING);
            if (workflowId.isPresent()) {
                workflowProgress.parentDied(run.jobId(), now);
            }
            return dead ? FailureResult.DEAD : FailureResult.RETRY_SCHEDULED;
        });

        // Counted after the commit, so a rolled-back result is never counted.
        metrics.attemptFinished(run.type(), result == FailureResult.FENCED ? JobAttemptOutcome.FENCED : outcome,
                Duration.ofMillis(Math.max(0, Duration.between(run.startedAt(), now).toMillis())));
        if (result == FailureResult.RETRY_SCHEDULED) {
            metrics.retryScheduled(run.type());
        }

        switch (result) {
            case RETRY_SCHEDULED -> {
                log.info("job failed, retry scheduled jobId={} type={} attempt={} workerId={} outcome={} runAt={}",
                        run.jobId(), run.type(), run.attempt(), run.workerId(), outcome, retryAt);
                requeue(run.jobId(), run.priority(), retryAt);
            }
            case DEAD -> {
                log.warn("job dead jobId={} type={} attempt={} workerId={} outcome={} permanent={}",
                        run.jobId(), run.type(), run.attempt(), run.workerId(), outcome, permanent);
                release(run.jobId());
            }
            case FENCED -> log.warn("fenced failure ignored jobId={} type={} attempt={} workerId={} outcome={}",
                    run.jobId(), run.type(), run.attempt(), run.workerId(), outcome);
        }
        return result;
    }

    /**
     * The reaper found a RUNNING row whose lease ran out. The attempt is recorded as WORKER_LOST (started_at
     * from the job row, duration up to now) and the usual retry or DEAD rule applies.
     *
     * <p>The update matches only while the row is still RUNNING for this attempt and worker and its lease is
     * still expired, so of several reapers exactly one wins and writes the attempt row.
     *
     * @param job the row as the reaper read it
     * @return true if this call recovered the job, false if someone else did or the lease was renewed
     */
    public boolean recoverLostJob(Job job) {
        Instant now = clock.instant();
        int attempt = job.getAttempt();
        String workerId = job.getLockedBy();
        boolean dead = attempt >= job.getMaxAttempts();
        // A job that dies keeps its run_at.
        Instant runAt = dead ? job.getRunAt() : now.plus(retryPolicy.delay(attempt));
        String error = "Worker lost: the lease of attempt " + attempt + " expired without a result"
                + (workerId == null ? "" : " (workerId=" + workerId + ")");
        Instant startedAt = job.getStartedAt() != null ? job.getStartedAt() : now;

        boolean deadInWorkflow = dead && job.getWorkflowId() != null;
        Boolean recovered = transactionTemplate.execute(status -> {
            if (deadInWorkflow) {
                workflowProgress.lock(job.getWorkflowId());
            }
            boolean accepted = stateMachine.transitionIfLeaseExpired(
                    job.getId(), attempt, workerId, dead ? JobStatus.DEAD : JobStatus.PENDING, error, runAt, now);
            if (accepted) {
                long durationMs = Math.max(0, Duration.between(startedAt, now).toMillis());
                attemptRepository.save(new JobAttempt(
                        job.getId(), attempt, workerId, startedAt, now,
                        JobAttemptOutcome.WORKER_LOST, error, durationMs));
                eventPublisher.publish(job.getId(), dead ? JobStatus.DEAD : JobStatus.PENDING);
                if (deadInWorkflow) {
                    workflowProgress.parentDied(job.getId(), now);
                }
            }
            return accepted;
        });
        if (!Boolean.TRUE.equals(recovered)) {
            return false;
        }
        metrics.workerLost(job.getType());
        if (!dead) {
            metrics.retryScheduled(job.getType());
        }

        if (dead) {
            log.warn("job dead after worker loss jobId={} type={} attempt={} workerId={}",
                    job.getId(), job.getType(), attempt, workerId);
            release(job.getId());
        } else {
            log.warn("job recovered after worker loss, retry scheduled jobId={} type={} attempt={} workerId={} runAt={}",
                    job.getId(), job.getType(), attempt, workerId, runAt);
            requeue(job.getId(), job.getPriority(), runAt);
        }
        return true;
    }

    public static String truncate(String text) {
        if (text == null || text.length() <= MAX_ERROR_CHARS) {
            return text;
        }
        return text.substring(0, MAX_ERROR_CHARS);
    }

    /**
     * Leaves jobs:processing first, then enters jobs:scheduled. The order matters: the promoter drops a due job
     * that is still in jobs:processing instead of readying it, and a delay of 0 is possible with full jitter.
     */
    private void requeue(UUID jobId, int priority, Instant runAt) {
        try {
            queueService.release(jobId);
            queueService.enqueueScheduled(jobId, priority, runAt.toEpochMilli());
        } catch (RuntimeException e) {
            log.warn("could not enqueue retry jobId={} in Redis, the reconciler repairs it: {}", jobId, e.toString());
        }
    }

    private void release(UUID jobId) {
        try {
            queueService.release(jobId);
        } catch (RuntimeException e) {
            log.warn("could not remove jobId={} from jobs:processing, the reaper will: {}", jobId, e.toString());
        }
    }

    private JobAttempt attemptRow(FailedRun run, Instant finishedAt, JobAttemptOutcome outcome, String error) {
        long durationMs = Math.max(0, Duration.between(run.startedAt(), finishedAt).toMillis());
        return new JobAttempt(
                run.jobId(), run.attempt(), run.workerId(), run.startedAt(), finishedAt, outcome, error, durationMs);
    }
}
