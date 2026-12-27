package com.mkalki.cloudtaskapi.workflow;

import com.mkalki.cloudtaskapi.job.Job;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.QueueEntry;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What a status change of one workflow job means for the rest of its graph (ADR 008). Used by the worker (success),
 * the failure service and the reaper (DEAD), and the admin API (retry), so it has no profile.
 *
 * <p>Every method except {@link #enqueue} runs inside the caller's transaction, in the SAME transaction as the
 * status change that triggered it, so the job and its children commit together or not at all. They are
 * {@code Propagation.MANDATORY}: called without a transaction they throw instead of quietly committing on their
 * own. The caller must have called {@link #lock} first, before it changed any job row. Status changes go through
 * {@link JobStateMachine}.
 *
 * <p>Lock order, everywhere: the workflow row, then job rows. Paths that touch one job row and never wait for the
 * workflow lock (claim, promote, lease renewal, retry with backoff) cannot close a wait cycle with this order.
 *
 * <p>Redis comes after the commit ({@link #enqueue}). If the process dies in between, the child is PENDING in
 * PostgreSQL but missing from Redis, and the reconciler adds it, like any other PENDING row.
 */
@Component
public class WorkflowProgress {

    private static final Logger log = LoggerFactory.getLogger(WorkflowProgress.class);

    /** A parent in one of these statuses has succeeded or may still succeed. */
    private static final Set<JobStatus> CAN_STILL_SUCCEED = EnumSet.of(
            JobStatus.SUCCEEDED, JobStatus.BLOCKED, JobStatus.PENDING, JobStatus.QUEUED, JobStatus.RUNNING);

    private final WorkflowRepository workflowRepository;
    private final JobDependencyRepository dependencies;
    private final JobRepository jobRepository;
    private final JobStateMachine stateMachine;
    private final QueueService queueService;
    private final JobEventPublisher eventPublisher;

    public WorkflowProgress(
            WorkflowRepository workflowRepository,
            JobDependencyRepository dependencies,
            JobRepository jobRepository,
            JobStateMachine stateMachine,
            QueueService queueService,
            JobEventPublisher eventPublisher
    ) {
        this.eventPublisher = eventPublisher;
        this.workflowRepository = workflowRepository;
        this.dependencies = dependencies;
        this.jobRepository = jobRepository;
        this.stateMachine = stateMachine;
        this.queueService = queueService;
    }

    /**
     * Locks the workflow row until the transaction ends. Always taken before any job row of the workflow is changed,
     * in every code path, so two transactions can never wait for each other's locks (no deadlock).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID workflowId) {
        workflowRepository.lockById(workflowId)
                .orElseThrow(() -> new IllegalStateException("Workflow " + workflowId + " does not exist"));
    }

    /**
     * A job's fenced SUCCEEDED update has just matched its row. Each child waits for one parent fewer; children that
     * reach 0 become PENDING. Only the run whose update matched calls this, so a duplicate or late completion
     * (fenced, 0 rows) never decrements a counter twice.
     *
     * @return the children that became PENDING, to be enqueued after the commit
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ReadyJob> parentSucceeded(UUID parentId, Instant now) {
        List<UUID> children = dependencies.childIdsOf(parentId);
        if (children.isEmpty()) {
            return List.of();
        }
        stateMachine.parentSucceeded(children, now);

        List<ReadyJob> ready = new ArrayList<>();
        for (QueueEntry child : jobRepository.findByIdInAndStatusAndPendingParents(children, JobStatus.BLOCKED, 0)) {
            if (stateMachine.unblock(child.getId(), now)) {
                ready.add(new ReadyJob(child.getId(), child.getPriority(), now));
                log.info("job unblocked jobId={} parentJobId={}", child.getId(), parentId);
            }
        }
        // Events leave after the commit, with the children's rows in their new status.
        eventPublisher.publishAll(ready.stream().map(ReadyJob::id).toList(), JobStatus.PENDING);
        return ready;
    }

    /**
     * A job has just become DEAD. Every BLOCKED job that depends on it, directly or not, becomes UPSTREAM_FAILED.
     * Jobs that already finished (or were cancelled) are left alone.
     *
     * @return how many jobs became UPSTREAM_FAILED
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int parentDied(UUID deadJobId, Instant now) {
        List<UUID> descendants = dependencies.descendantIdsOf(deadJobId);
        int failed = stateMachine.markUpstreamFailed(descendants, now);
        if (failed > 0) {
            log.warn("upstream failed jobs={} deadJobId={}", failed, deadJobId);
            // Includes descendants that were already UPSTREAM_FAILED (another parent died earlier): a repeated
            // event for the same status is harmless to the dashboard.
            eventPublisher.publishAll(
                    jobRepository.findIdsByIdInAndStatus(descendants, JobStatus.UPSTREAM_FAILED),
                    JobStatus.UPSTREAM_FAILED);
        }
        return failed;
    }

    /**
     * An admin has just moved a DEAD job back to PENDING. Its UPSTREAM_FAILED descendants become BLOCKED again with
     * a fresh counter (the parents that have not succeeded yet), but only where every parent can still succeed. A
     * job that also waits for another DEAD or CANCELLED parent stays UPSTREAM_FAILED; retrying that other parent
     * later re-opens it.
     *
     * <p>A workflow has at most 100 jobs, so the whole graph is read into memory. Each pass re-opens the jobs whose
     * parents are all fine, which may make their children eligible in the next pass. It stops when a pass changes
     * nothing, so every job is looked at most 100 times.
     *
     * @return descendants whose parents had all succeeded already: they are PENDING now and must be enqueued
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ReadyJob> reopenDescendants(UUID workflowId, UUID reopenedJobId, Instant now) {
        List<UUID> descendants = dependencies.descendantIdsOf(reopenedJobId);
        if (descendants.isEmpty()) {
            return List.of();
        }
        Map<UUID, JobStatus> status = new HashMap<>();
        Map<UUID, Integer> priority = new HashMap<>();
        for (Job job : jobRepository.findByWorkflowIdOrderByWorkflowKeyAsc(workflowId)) {
            status.put(job.getId(), job.getStatus());
            priority.put(job.getId(), job.getPriority());
        }
        Map<UUID, List<UUID>> parents = dependencies.parentsByJob(workflowId);

        List<ReadyJob> ready = new ArrayList<>();
        List<UUID> stillBlocked = new ArrayList<>();
        Set<UUID> decided = new HashSet<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (UUID id : descendants) {
                if (decided.contains(id) || status.get(id) != JobStatus.UPSTREAM_FAILED) {
                    continue;
                }
                List<UUID> waitsFor = parents.getOrDefault(id, List.of());
                if (!waitsFor.stream().allMatch(parent -> CAN_STILL_SUCCEED.contains(status.get(parent)))) {
                    continue;
                }
                decided.add(id);
                changed = true;
                int pending = (int) waitsFor.stream().filter(parent -> status.get(parent) != JobStatus.SUCCEEDED).count();
                if (!stateMachine.reblock(id, pending, now)) {
                    continue;
                }
                status.put(id, JobStatus.BLOCKED);
                if (pending == 0 && stateMachine.unblock(id, now)) {
                    status.put(id, JobStatus.PENDING);
                    ready.add(new ReadyJob(id, priority.get(id), now));
                } else {
                    stillBlocked.add(id);
                }
                log.info("job re-opened after admin retry jobId={} pendingParents={} retriedJobId={}",
                        id, pending, reopenedJobId);
            }
        }
        eventPublisher.publishAll(stillBlocked, JobStatus.BLOCKED);
        eventPublisher.publishAll(ready.stream().map(ReadyJob::id).toList(), JobStatus.PENDING);
        return ready;
    }

    /**
     * The reconciler's safety net for one BLOCKED job whose counter is 0: under the workflow lock, BLOCKED to
     * PENDING. Empty when the job is not in a workflow, or is no longer BLOCKED at 0 once the lock is held.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ReadyJob> releaseIfNoParentsLeft(UUID jobId, Instant now) {
        Optional<UUID> workflowId = jobRepository.findWorkflowIdById(jobId);
        if (workflowId.isEmpty()) {
            return Optional.empty();
        }
        lock(workflowId.get());
        List<QueueEntry> entry = jobRepository.findByIdInAndStatusAndPendingParents(List.of(jobId), JobStatus.BLOCKED, 0);
        if (entry.isEmpty() || !stateMachine.unblock(jobId, now)) {
            return Optional.empty();
        }
        eventPublisher.publish(jobId, JobStatus.PENDING);
        return Optional.of(new ReadyJob(jobId, entry.get(0).getPriority(), now));
    }

    /**
     * After the commit: puts jobs that became PENDING into jobs:scheduled. A Redis failure is repaired by the
     * reconciler. Refuses to run inside a transaction: Redis would then hold a job whose row may still roll back,
     * and the promoter would drop it as "missing".
     */
    public void enqueue(List<ReadyJob> ready) {
        if (!ready.isEmpty() && TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Workflow jobs are enqueued only after the transaction has committed");
        }
        for (ReadyJob job : ready) {
            try {
                queueService.enqueueScheduled(job.id(), job.priority(), job.runAt().toEpochMilli());
            } catch (RuntimeException e) {
                log.warn("could not enqueue jobId={} in Redis, the reconciler repairs it: {}", job.id(), e.toString());
            }
        }
    }
}
