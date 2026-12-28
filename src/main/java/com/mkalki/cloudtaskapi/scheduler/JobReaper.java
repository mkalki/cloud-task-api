package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.Job;
import com.mkalki.cloudtaskapi.job.JobFailureService;
import com.mkalki.cloudtaskapi.job.JobMdc;
import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.QueueService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Recovers jobs whose worker vanished. One run has two parts. Every change is a conditional update, so any
 * number of scheduler instances may run it at the same time.
 *
 * <p>Part 1, PostgreSQL decides: RUNNING rows whose lease is expired go through
 * {@link JobFailureService#recoverLostJob}: a WORKER_LOST attempt, then retry or DEAD. This works even when Redis
 * lost jobs:processing completely.
 *
 * <p>Part 2, Redis housekeeping: entries of jobs:processing whose deadline passed are checked against the row.
 * <ul>
 *   <li>QUEUED: a worker died between its Redis claim and its database claim. The job goes back to jobs:ready.</li>
 *   <li>RUNNING and the database lease is expired: recovered as in part 1.</li>
 *   <li>RUNNING and the database lease is still valid: the row is left alone (the worker renewed it). Only the
 *       stale entry is removed. The fence protects the result of a worker that is in fact still alive.</li>
 *   <li>Finished, missing, PENDING or BLOCKED: the entry is junk and is removed. A leftover entry would make the
 *       promoter drop the job instead of readying it.</li>
 * </ul>
 *
 * <p>An entry is removed with {@link QueueService#releaseIfExpired}, which re-checks the deadline inside Redis.
 * A worker that renewed the lease between the reaper's read and its removal keeps its entry.
 */
@Service
@Profile("scheduler")
public class JobReaper {

    private static final Logger log = LoggerFactory.getLogger(JobReaper.class);

    private final JobRepository jobRepository;
    private final JobFailureService failureService;
    private final QueueService queueService;
    private final SchedulerProperties properties;
    private final Clock clock;

    public JobReaper(
            JobRepository jobRepository,
            JobFailureService failureService,
            QueueService queueService,
            SchedulerProperties properties,
            Clock clock
    ) {
        this.jobRepository = jobRepository;
        this.failureService = failureService;
        this.queueService = queueService;
        this.properties = properties;
        this.clock = clock;
    }

    public ReapResult reap() {
        int recovered = recoverExpiredRows();
        int putBack = 0;
        int removed = 0;
        for (UUID id : queueService.expiredProcessing(clock.millis(), properties.reapBatchSize())) {
            try (JobMdc ignored = JobMdc.put(id, null, null)) {
                switch (handleEntry(id)) {
                    case PUT_BACK -> putBack++;
                    case REMOVED -> removed++;
                    case RECOVERED -> recovered++;
                    case NONE -> {
                    }
                }
            } catch (RuntimeException e) {
                log.warn("reaper could not handle jobs:processing entry jobId={}, the next run tries again: {}",
                        id, e.toString());
            }
        }

        ReapResult result = new ReapResult(recovered, putBack, removed);
        if (result.total() > 0) {
            log.info("reaper run: lostJobsRecovered={} queuedPutBack={} staleEntriesRemoved={}",
                    result.lostJobsRecovered(), result.queuedPutBack(), result.staleEntriesRemoved());
        }
        return result;
    }

    private int recoverExpiredRows() {
        List<Job> expired = jobRepository.findByStatusAndLeaseExpiresAtBeforeOrderByLeaseExpiresAtAsc(
                JobStatus.RUNNING, clock.instant(), Limit.of(properties.reapBatchSize()));
        int recovered = 0;
        for (Job job : expired) {
            if (recover(job)) {
                recovered++;
            }
        }
        return recovered;
    }

    private EntryAction handleEntry(UUID id) {
        long nowMs = clock.millis();
        Optional<Job> row = jobRepository.findById(id);
        if (row.isEmpty() || row.get().getStatus().isTerminal()) {
            return removeEntry(id, nowMs);
        }

        Job job = row.get();
        switch (job.getStatus()) {
            case QUEUED -> {
                // enqueue_ready.lua refuses a job that is in processing, so the entry goes first.
                if (!queueService.releaseIfExpired(id, nowMs)) {
                    return EntryAction.NONE;
                }
                queueService.enqueueReady(id, job.getPriority(), job.getRunAt().toEpochMilli());
                log.info("queued job put back in ready, its claimant never started it jobId={} type={}",
                        id, job.getType());
                return EntryAction.PUT_BACK;
            }
            case RUNNING -> {
                Instant lease = job.getLeaseExpiresAt();
                if (lease != null && lease.isBefore(clock.instant())) {
                    if (recover(job)) {
                        return EntryAction.RECOVERED;
                    }
                    // Another reaper recovered it, or it was renewed a moment ago: the entry is theirs to clean.
                    return EntryAction.NONE;
                }
                EntryAction action = removeEntry(id, nowMs);
                if (action == EntryAction.REMOVED) {
                    log.warn("stale jobs:processing entry removed, the database lease is still valid jobId={} type={} attempt={} workerId={}",
                            id, job.getType(), job.getAttempt(), job.getLockedBy());
                }
                return action;
            }
            default -> {
                return removeEntry(id, nowMs);
            }
        }
    }

    private EntryAction removeEntry(UUID id, long nowMs) {
        return queueService.releaseIfExpired(id, nowMs) ? EntryAction.REMOVED : EntryAction.NONE;
    }

    private boolean recover(Job job) {
        // The worker id of the run that is being taken over, not of this scheduler.
        try (JobMdc ignored = JobMdc.put(job.getId(), job.getAttempt(), job.getLockedBy())) {
            return failureService.recoverLostJob(job);
        } catch (RuntimeException e) {
            log.warn("reaper could not recover jobId={}, the next run tries again: {}", job.getId(), e.toString());
            return false;
        }
    }

    private enum EntryAction {
        PUT_BACK, REMOVED, RECOVERED, NONE
    }

    /**
     * @param lostJobsRecovered   RUNNING rows with an expired lease that this run moved to PENDING or DEAD
     * @param queuedPutBack       QUEUED rows put back in jobs:ready
     * @param staleEntriesRemoved junk entries removed from jobs:processing
     */
    public record ReapResult(int lostJobsRecovered, int queuedPutBack, int staleEntriesRemoved) {

        int total() {
            return lostJobsRecovered + queuedPutBack + staleEntriesRemoved;
        }
    }
}
