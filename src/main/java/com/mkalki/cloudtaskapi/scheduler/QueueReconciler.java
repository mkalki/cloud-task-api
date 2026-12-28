package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobMdc;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.QueueEntry;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.workflow.ReadyJob;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Rebuilds the Redis queues from PostgreSQL. Every step is idempotent (ZADD writes the same
 * score, enqueue_ready.lua adds only when absent), so any number of instances may run it at
 * once and an interrupted run can simply be repeated.
 *
 * - PENDING rows are put in jobs:scheduled.
 * - QUEUED rows that are in neither jobs:ready nor jobs:processing are put in jobs:ready.
 * - RUNNING rows that are not in jobs:processing get their entry back, with the lease deadline stored
 *   in PostgreSQL. After a Redis wipe the worker's next lease renewal then succeeds and the job keeps running.
 *   A dead worker's entry is already expired, so the reaper recovers it.
 *
 * Rows are read in pages ordered by id. The cursor is the last id the database returned and is
 * handed back to the database unchanged, so Java never has to compare UUIDs (Java and
 * PostgreSQL order them differently).
 */
@Service
@Profile("scheduler")
public class QueueReconciler {

    private static final Logger log = LoggerFactory.getLogger(QueueReconciler.class);
    private static final UUID LOWEST_UUID = new UUID(0L, 0L);

    private final JobRepository jobRepository;
    private final WorkflowProgress workflowProgress;
    private final QueueService queueService;
    private final SchedulerProperties properties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public QueueReconciler(
            JobRepository jobRepository,
            WorkflowProgress workflowProgress,
            QueueService queueService,
            SchedulerProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.jobRepository = jobRepository;
        this.workflowProgress = workflowProgress;
        this.queueService = queueService;
        this.properties = properties;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public ReconcileResult reconcile() {
        int pending = 0;
        int restored = 0;
        int running = 0;
        int released = releaseBlockedWithNoParentsLeft();

        UUID cursor = LOWEST_UUID;
        List<QueueEntry> page;
        do {
            page = nextPage(JobStatus.PENDING, cursor);
            for (QueueEntry entry : page) {
                queueService.enqueueScheduled(entry.getId(), entry.getPriority(), entry.getRunAt().toEpochMilli());
                pending++;
            }
            cursor = page.isEmpty() ? cursor : page.get(page.size() - 1).getId();
        } while (page.size() == properties.reconcileBatchSize());

        cursor = LOWEST_UUID;
        do {
            page = nextPage(JobStatus.QUEUED, cursor);
            for (QueueEntry entry : page) {
                if (queueService.enqueueReady(entry.getId(), entry.getPriority(), entry.getRunAt().toEpochMilli())) {
                    restored++;
                }
            }
            cursor = page.isEmpty() ? cursor : page.get(page.size() - 1).getId();
        } while (page.size() == properties.reconcileBatchSize());

        cursor = LOWEST_UUID;
        do {
            page = nextPage(JobStatus.RUNNING, cursor);
            for (QueueEntry entry : page) {
                if (entry.getLeaseExpiresAt() != null
                        && queueService.restoreProcessing(entry.getId(), entry.getLeaseExpiresAt().toEpochMilli())) {
                    running++;
                }
            }
            cursor = page.isEmpty() ? cursor : page.get(page.size() - 1).getId();
        } while (page.size() == properties.reconcileBatchSize());

        if (restored > 0 || running > 0 || released > 0) {
            log.info("reconciled queues: pendingEnsured={} queuedRestored={} runningRestored={} blockedReleased={}",
                    pending, restored, running, released);
        } else {
            log.debug("reconciled queues: pendingEnsured={} queuedRestored=0", pending);
        }
        return new ReconcileResult(pending, restored, running, released);
    }

    /**
     * A workflow job whose parents have all succeeded becomes PENDING in the same transaction as the last parent's
     * success, so a BLOCKED row with pending_parents = 0 should never exist. If one does (a bug, or a row fixed by
     * hand), it is released here and enqueued after the commit, so the workflow still finishes. Each release takes the
     * workflow lock first, like every other change to a workflow's jobs. It runs before the PENDING pass, so a
     * released job whose enqueue failed is also covered by that pass on the next run.
     */
    private int releaseBlockedWithNoParentsLeft() {
        int released = 0;
        UUID cursor = LOWEST_UUID;
        List<UUID> ids;
        do {
            ids = jobRepository.findBlockedReadyIds(cursor, properties.reconcileBatchSize());
            for (UUID id : ids) {
                try (JobMdc ignored = JobMdc.put(id, null, null)) {
                    if (releaseOne(id)) {
                        released++;
                    }
                }
            }
            cursor = ids.isEmpty() ? cursor : ids.get(ids.size() - 1);
        } while (ids.size() == properties.reconcileBatchSize());
        return released;
    }

    /** @return true if the job was moved to PENDING */
    private boolean releaseOne(UUID id) {
        Instant now = clock.instant();
        // One short transaction per job: workflow lock first, then the job row (WorkflowProgress.lock).
        Optional<ReadyJob> ready = transactionTemplate.execute(
                tx -> workflowProgress.releaseIfNoParentsLeft(id, now));
        if (ready == null || ready.isEmpty()) {
            return false;
        }
        queueService.enqueueScheduled(id, ready.get().priority(), ready.get().runAt().toEpochMilli());
        log.warn("released BLOCKED job with no parents left jobId={}", id);
        return true;
    }

    private List<QueueEntry> nextPage(JobStatus status, UUID cursor) {
        return jobRepository.findByStatusAndIdGreaterThanOrderByIdAsc(
                status, cursor, Limit.of(properties.reconcileBatchSize()));
    }

    /**
     * @param pendingEnsured PENDING rows written to jobs:scheduled (a no-op for those already there)
     * @param queuedRestored QUEUED rows that were in neither ready nor processing and were added to ready
     * @param runningRestored RUNNING rows that were missing from processing and were added back
     * @param blockedReleased BLOCKED workflow jobs with no parent left that were made PENDING (normally 0)
     */
    public record ReconcileResult(int pendingEnsured, int queuedRestored, int runningRestored, int blockedReleased) {
    }
}
