package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.Job;
import com.mkalki.cloudtaskapi.job.JobAttempt;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.JobAttemptRepository;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.metrics.JobMetrics;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import com.mkalki.cloudtaskapi.workflow.ReadyJob;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The database side of running a job: claim, lease renewal and the fenced result.
 * Every status change goes through {@link JobStateMachine}; this class only decides what to write.
 */
@Service
@Profile("worker")
public class JobRunService {

    private static final Logger log = LoggerFactory.getLogger(JobRunService.class);

    private final JobRepository jobRepository;
    private final JobAttemptRepository attemptRepository;
    private final JobStateMachine stateMachine;
    private final WorkflowProgress workflowProgress;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JobEventPublisher eventPublisher;
    private final JobMetrics metrics;

    public JobRunService(
            JobRepository jobRepository,
            JobAttemptRepository attemptRepository,
            JobStateMachine stateMachine,
            WorkflowProgress workflowProgress,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JobEventPublisher eventPublisher,
            JobMetrics metrics
    ) {
        this.eventPublisher = eventPublisher;
        this.metrics = metrics;
        this.jobRepository = jobRepository;
        this.attemptRepository = attemptRepository;
        this.stateMachine = stateMachine;
        this.workflowProgress = workflowProgress;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * One conditional update QUEUED to RUNNING. Empty means the row is not QUEUED: it was cancelled,
     * it is already finished, or it is still PENDING because the promoter has not run its SQL step yet.
     * The caller then drops the Redis claim.
     *
     * @param leaseMs how long the new lease lasts
     */
    public Optional<ClaimedJob> claim(UUID id, String workerId, long leaseMs) {
        Instant now = clock.instant();
        if (!stateMachine.claim(id, workerId, now, now.plusMillis(leaseMs))) {
            return Optional.empty();
        }

        // The row is RUNNING and held by this worker, so nobody else changes attempt or payload now
        // (a cancel changes the status only).
        Optional<Job> row = jobRepository.findById(id);
        if (row.isEmpty() || !workerId.equals(row.get().getLockedBy())) {
            log.warn("claimed job could not be read back jobId={} workerId={}", id, workerId);
            return Optional.empty();
        }
        Job job = row.get();
        eventPublisher.publish(id, JobStatus.RUNNING);
        // run_at is when the job became due (submit time, retry time or unblock time), started_at is now.
        metrics.scheduleLag(Duration.between(job.getRunAt(), job.getStartedAt()));
        return Optional.of(new ClaimedJob(
                job.getId(),
                job.getOwnerId(),
                job.getType(),
                job.getAttempt(),
                job.getPayload(),
                job.getTimeoutSeconds(),
                job.getMaxAttempts(),
                job.getPriority(),
                workerId,
                job.getStartedAt()));
    }

    /** @return false when the row is no longer RUNNING for this attempt and worker, so the lease is lost */
    public boolean renewLease(ClaimedJob job, long leaseMs) {
        Instant expires = clock.instant().plusMillis(leaseMs);
        return jobRepository.extendLeaseIfOwned(
                job.id(), JobStatus.RUNNING, job.attempt(), job.workerId(), expires) == 1;
    }

    /**
     * Records a successful run. The job update is fenced (id, RUNNING, attempt, worker).
     * If it changes no row the result is ignored and the attempt is stored as FENCED instead.
     * The job update and the attempt row commit together. Failures go to {@link JobFailureService}.
     *
     * @return true if the result was accepted
     */
    public boolean succeed(ClaimedJob job) {
        Instant finishedAt = clock.instant();

        Success success = transactionTemplate.execute(status -> {
            // A workflow job: lock the workflow before touching any job row (see WorkflowProgress.lock).
            Optional<UUID> workflowId = jobRepository.findWorkflowIdById(job.id());
            workflowId.ifPresent(workflowProgress::lock);

            boolean ok = stateMachine.transitionIfOwned(
                    job.id(), job.attempt(), job.workerId(), JobStatus.SUCCEEDED, null, finishedAt);
            JobAttemptOutcome outcome = ok ? JobAttemptOutcome.SUCCEEDED : JobAttemptOutcome.FENCED;
            String error = ok ? null : "Result ignored (SUCCEEDED)";
            attemptRepository.save(attemptRow(job, finishedAt, outcome, error));
            if (ok) {
                // Sent after the transaction commits, and never when it rolls back.
                eventPublisher.publish(job.id(), JobStatus.SUCCEEDED);
            }

            // Only the run whose fenced update matched releases the children, so a duplicate completion
            // cannot decrement their counters twice.
            List<ReadyJob> ready = ok && workflowId.isPresent()
                    ? workflowProgress.parentSucceeded(job.id(), finishedAt)
                    : List.of();
            return new Success(ok, ready);
        });

        // Counted after the commit, so a rolled-back result is never counted.
        metrics.attemptFinished(job.type(),
                success.accepted() ? JobAttemptOutcome.SUCCEEDED : JobAttemptOutcome.FENCED,
                duration(job, finishedAt));
        workflowProgress.enqueue(success.ready());
        return success.accepted();
    }

    /** The lease was lost while the handler ran. The job row is not touched; only the attempt is recorded. */
    public void recordLostLease(ClaimedJob job) {
        Instant finishedAt = clock.instant();
        attemptRepository.save(attemptRow(job, finishedAt, JobAttemptOutcome.FENCED,
                "Lease lost: the handler was interrupted and no result was reported"));
        metrics.attemptFinished(job.type(), JobAttemptOutcome.FENCED, duration(job, finishedAt));
    }

    private static Duration duration(ClaimedJob job, Instant finishedAt) {
        return Duration.ofMillis(Math.max(0, Duration.between(job.startedAt(), finishedAt).toMillis()));
    }

    private JobAttempt attemptRow(ClaimedJob job, Instant finishedAt, JobAttemptOutcome outcome, String error) {
        long durationMs = Math.max(0, Duration.between(job.startedAt(), finishedAt).toMillis());
        return new JobAttempt(
                job.id(), job.attempt(), job.workerId(), job.startedAt(), finishedAt, outcome, error, durationMs);
    }

    /** @param ready workflow children released by this success, enqueued after the commit */
    private record Success(boolean accepted, List<ReadyJob> ready) {
    }
}
