package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobMdc;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.QueueEntry;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.realtime.JobEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * One promote run: Redis scheduled -> ready (atomic Lua), then PostgreSQL PENDING -> QUEUED
 * (conditional SQL). Safe to run in several scheduler instances at the same time.
 *
 * If the process dies between the two steps, a job sits in Redis ready while PostgreSQL still
 * says PENDING. Nothing is lost: the reconciler puts it back in scheduled, the next run moves
 * it again (ZADD NX leaves the ready entry alone) and the DB update then succeeds.
 *
 * A worker can claim a job from ready before its row is QUEUED (the SQL step runs one job at a
 * time, after the whole batch is in ready). Its claim then finds a PENDING row and drops the job
 * from Redis. So after the batch every job this run made QUEUED is put in ready again; that call
 * does nothing for a job that is still in ready or that a worker holds. Found by the F8 load test,
 * where up to 13% of the jobs waited for the reconciler (up to 60 s) instead. A worker that drops its
 * claim only after this check (it would have to stall for the rest of the batch) still waits for the reconciler.
 */
@Service
@Profile("scheduler")
public class JobPromoter {

    private static final Logger log = LoggerFactory.getLogger(JobPromoter.class);

    private final QueueService queueService;
    private final JobRepository jobRepository;
    private final JobStateMachine stateMachine;
    private final SchedulerProperties properties;
    private final Clock clock;
    private final JobEventPublisher eventPublisher;

    public JobPromoter(
            QueueService queueService,
            JobRepository jobRepository,
            JobStateMachine stateMachine,
            SchedulerProperties properties,
            Clock clock,
            JobEventPublisher eventPublisher
    ) {
        this.eventPublisher = eventPublisher;
        this.queueService = queueService;
        this.jobRepository = jobRepository;
        this.stateMachine = stateMachine;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return the ids this call moved from PENDING to QUEUED */
    public List<UUID> promoteDue() {
        List<UUID> promoted = queueService.promoteDue(clock.millis(), properties.promoteBatchSize());

        List<UUID> queued = new ArrayList<>();
        for (UUID id : promoted) {
            try (JobMdc ignored = JobMdc.put(id, null, null)) {
                if (stateMachine.transitionIf(id, JobStatus.PENDING, JobStatus.QUEUED, clock.instant())) {
                    queued.add(id);
                    log.info("job queued jobId={}", id);
                    eventPublisher.publish(id, JobStatus.QUEUED);
                } else {
                    dropIfNotRunnable(id);
                }
            } catch (RuntimeException e) {
                // The job stays in Redis ready while the row is still PENDING. The reconciler repairs it.
                log.warn("could not mark jobId={} QUEUED, leaving it to the reconciler: {}", id, e.toString());
            }
        }
        restoreDroppedClaims(queued);
        return queued;
    }

    /**
     * Puts back in ready the jobs of this run that a worker claimed too early and dropped (see the class comment).
     * enqueue_ready.lua adds a job only if it is neither in ready nor in processing, so the jobs that are fine
     * are left alone. Rows that are no longer QUEUED (already claimed, or cancelled) are skipped.
     */
    private void restoreDroppedClaims(List<UUID> queued) {
        if (queued.isEmpty()) {
            return;
        }
        try {
            for (QueueEntry entry : jobRepository.findByIdInAndStatus(queued, JobStatus.QUEUED)) {
                if (queueService.enqueueReady(entry.getId(), entry.getPriority(), entry.getRunAt().toEpochMilli())) {
                    log.info("job put back in ready after a dropped claim jobId={}", entry.getId());
                }
            }
        } catch (RuntimeException e) {
            // Best effort. A QUEUED job that is in no Redis queue is restored by the reconciler.
            log.warn("could not re-check the promoted jobs, leaving them to the reconciler: {}", e.toString());
        }
    }

    /**
     * The conditional update changed no row. If the row is missing or finished (a cancel raced
     * with the promotion), the Redis entry is junk and is removed. If the job is already QUEUED
     * or RUNNING the entry is legitimate and stays.
     */
    private void dropIfNotRunnable(UUID id) {
        Optional<JobStatus> status = jobRepository.findStatusById(id);
        if (status.isEmpty() || status.get().isTerminal()) {
            queueService.remove(id);
            log.info("dropped jobId={} from Redis because its row is {}", id, status.map(Enum::name).orElse("missing"));
        }
    }
}
