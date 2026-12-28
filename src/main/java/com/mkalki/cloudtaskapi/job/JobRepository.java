package com.mkalki.cloudtaskapi.job;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, UUID>, JpaSpecificationExecutor<Job> {

    Optional<Job> findByIdAndOwnerId(UUID id, Long ownerId);

    Optional<Job> findByOwnerIdAndIdempotencyKey(Long ownerId, String idempotencyKey);

    @Query("select j.status from Job j where j.id = :id")
    Optional<JobStatus> findStatusById(@Param("id") UUID id);

    /** For the DEAD-count gauge (F7). Served by idx_jobs_status_run_at, whose first column is status. */
    long countByStatus(JobStatus status);

    /**
     * One page for the queue reconciler. The database orders by id, so the last id returned is
     * the cursor for the next page. Only id, priority and run_at are read, never the payload.
     */
    List<QueueEntry> findByStatusAndIdGreaterThanOrderByIdAsc(JobStatus status, UUID afterId, Limit limit);

    /** The promoter's jobs that are still in {@code status}, with what jobs:ready needs. Never reads the payload. */
    List<QueueEntry> findByIdInAndStatus(Collection<UUID> ids, JobStatus status);

    /**
     * Jobs that count toward the per-user cap ({@link JobStatus#activeStatuses()}).
     * The statuses are literals, not parameters, so PostgreSQL can use the partial index
     * idx_jobs_owner_active (V11). Keep the list in sync with JobStatus; a test checks it.
     */
    @Query(value = """
            select count(*) from jobs
             where owner_id = :ownerId
               and status in ('BLOCKED', 'PENDING', 'QUEUED', 'RUNNING')
            """, nativeQuery = true)
    long countActiveByOwnerId(@Param("ownerId") Long ownerId);

    /**
     * Conditional status change: only updates the row if it is still in {@code from}.
     * Always bumps {@code version}, so a JPA entity loaded before this update can no longer
     * be saved over it. Returns the number of rows changed (0 or 1).
     *
     * <p>Call it through {@link JobStateMachine#transitionIf} only, which checks that the move
     * is legal. {@code clearAutomatically} detaches loaded jobs, so the next read sees the row
     * as it is in the database instead of a stale cached copy.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = :finishedAt,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
            """)
    int updateStatusIfCurrent(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("now") Instant now,
            @Param("finishedAt") Instant finishedAt);

    /**
     * A worker's claim: QUEUED to RUNNING, one more attempt, who holds the job and until when.
     * Call it through {@link JobStateMachine#claim} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.attempt = j.attempt + 1,
                   j.lockedBy = :workerId,
                   j.leaseExpiresAt = :leaseExpiresAt,
                   j.startedAt = :now,
                   j.updatedAt = :now,
                   j.finishedAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
            """)
    int claimIfQueued(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("workerId") String workerId,
            @Param("now") Instant now,
            @Param("leaseExpiresAt") Instant leaseExpiresAt);

    /** Lease renewal. Changes a row only while this worker still holds this attempt. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.leaseExpiresAt = :leaseExpiresAt,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :status
               and j.attempt = :attempt
               and j.lockedBy = :workerId
            """)
    int extendLeaseIfOwned(
            @Param("id") UUID id,
            @Param("status") JobStatus status,
            @Param("attempt") int attempt,
            @Param("workerId") String workerId,
            @Param("leaseExpiresAt") Instant leaseExpiresAt);

    /**
     * The fenced result of a run. Matches only while the row is in {@code from} for this attempt and
     * this worker. Call it through {@link JobStateMachine#transitionIfOwned} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = :finishedAt,
                   j.lastError = :lastError,
                   j.leaseExpiresAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
               and j.attempt = :attempt
               and j.lockedBy = :workerId
            """)
    int updateStatusIfOwned(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("attempt") int attempt,
            @Param("workerId") String workerId,
            @Param("lastError") String lastError,
            @Param("now") Instant now,
            @Param("finishedAt") Instant finishedAt);

    /**
     * The fenced result of a failed run that has attempts left: back to PENDING with a new run_at.
     * Same fence as {@link #updateStatusIfOwned}. Call it through {@link JobStateMachine#retryIfOwned} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = null,
                   j.lastError = :lastError,
                   j.runAt = :runAt,
                   j.leaseExpiresAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
               and j.attempt = :attempt
               and j.lockedBy = :workerId
            """)
    int updateRetryIfOwned(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("attempt") int attempt,
            @Param("workerId") String workerId,
            @Param("lastError") String lastError,
            @Param("runAt") Instant runAt,
            @Param("now") Instant now);

    /**
     * The reaper's update for a run whose worker vanished: matches only while the row is still RUNNING for
     * this attempt and worker AND its lease is still expired. A lease renewed a moment ago matches nothing.
     * Of several reapers acting on the same row, exactly one gets 1. Call it through
     * {@link JobStateMachine#transitionIfLeaseExpired} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = :finishedAt,
                   j.lastError = :lastError,
                   j.runAt = :runAt,
                   j.leaseExpiresAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
               and j.attempt = :attempt
               and j.lockedBy = :workerId
               and j.leaseExpiresAt < :now
            """)
    int updateStatusIfLeaseExpired(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("attempt") int attempt,
            @Param("workerId") String workerId,
            @Param("lastError") String lastError,
            @Param("runAt") Instant runAt,
            @Param("now") Instant now,
            @Param("finishedAt") Instant finishedAt);

    /**
     * Admin retry of a dead job: back to PENDING, attempts reset to 0, runnable now. last_error stays until
     * the next run overwrites it. Call it through {@link JobStateMachine#reopen} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.attempt = 0,
                   j.runAt = :now,
                   j.updatedAt = :now,
                   j.finishedAt = null,
                   j.lockedBy = null,
                   j.leaseExpiresAt = null,
                   j.startedAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
            """)
    int reopenIfCurrent(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("now") Instant now);

    /** Admin delete: removes the row only while it has this status. Its attempts go with it (ON DELETE CASCADE). */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Job j where j.id = :id and j.status = :status")
    int deleteByIdIfStatus(@Param("id") UUID id, @Param("status") JobStatus status);

    /** RUNNING rows whose lease ran out, oldest first. The reaper's main query (index idx_jobs_running_lease). */
    List<Job> findByStatusAndLeaseExpiresAtBeforeOrderByLeaseExpiresAtAsc(
            JobStatus status, Instant before, Limit limit);

    // ---------- workflows (F5) ----------

    /** Empty for a standalone job. The workflow of a job never changes, so no lock is needed to read it. */
    @Query("select j.workflowId from Job j where j.id = :id")
    Optional<UUID> findWorkflowIdById(@Param("id") UUID id);

    List<Job> findByWorkflowIdOrderByWorkflowKeyAsc(UUID workflowId);

    /** What a job event needs (F6). Never reads the payload or the error text. */
    @Query("""
            select j.id as id, j.workflowId as workflowId, j.ownerId as ownerId, j.type as type, j.attempt as attempt
              from Job j
             where j.id in :ids
            """)
    List<JobEventView> findEventViewsByIdIn(@Param("ids") Collection<UUID> ids);

    /** The ids among {@code ids} that are in {@code status} right now. */
    @Query("select j.id from Job j where j.id in :ids and j.status = :status")
    List<UUID> findIdsByIdInAndStatus(@Param("ids") Collection<UUID> ids, @Param("status") JobStatus status);

    @Query("select j.id from Job j where j.workflowId = :workflowId and j.status in :statuses")
    List<UUID> findIdsByWorkflowIdAndStatusIn(
            @Param("workflowId") UUID workflowId, @Param("statuses") Collection<JobStatus> statuses);

    /** The children among {@code ids} that are in {@code status} and wait for exactly {@code pendingParents} parents. */
    List<QueueEntry> findByIdInAndStatusAndPendingParents(Collection<UUID> ids, JobStatus status, int pendingParents);

    /**
     * One page of BLOCKED jobs whose parents have all succeeded, for the reconciler. Normally empty: a job reaches 0
     * in the same transaction that makes it PENDING. Literals, not parameters, so idx_jobs_blocked_ready is used.
     */
    @Query(value = """
            select id from jobs
             where status = 'BLOCKED' and pending_parents = 0 and id > :afterId
             order by id
             limit :limit
            """, nativeQuery = true)
    List<UUID> findBlockedReadyIds(@Param("afterId") UUID afterId, @Param("limit") int limit);

    /**
     * A parent succeeded: each of its BLOCKED children waits for one parent fewer. Only BLOCKED rows with a positive
     * counter change, so a cancelled child is left alone. Call it through {@link JobStateMachine#parentSucceeded} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.pendingParents = j.pendingParents - 1,
                   j.updatedAt = :now,
                   j.version = j.version + 1
             where j.id in :ids
               and j.status = :status
               and j.pendingParents > 0
            """)
    int decrementPendingParents(
            @Param("ids") Collection<UUID> ids,
            @Param("status") JobStatus status,
            @Param("now") Instant now);

    /**
     * BLOCKED to PENDING once no parent is left, runnable now. Call it through {@link JobStateMachine#unblock} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.runAt = :now,
                   j.updatedAt = :now,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
               and j.pendingParents = 0
            """)
    int unblockIfReady(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("now") Instant now);

    /**
     * A parent died: these BLOCKED descendants can never run. Call it through
     * {@link JobStateMachine#markUpstreamFailed} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = :now,
                   j.version = j.version + 1
             where j.id in :ids
               and j.status = :from
            """)
    int updateStatusIfCurrentIn(
            @Param("ids") Collection<UUID> ids,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("now") Instant now);

    /**
     * Admin retry of a dead ancestor: an UPSTREAM_FAILED job waits again, for {@code pendingParents} parents.
     * Call it through {@link JobStateMachine#reblock} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.pendingParents = :pendingParents,
                   j.updatedAt = :now,
                   j.finishedAt = null,
                   j.version = j.version + 1
             where j.id = :id
               and j.status = :from
            """)
    int reblockIfCurrent(
            @Param("id") UUID id,
            @Param("from") JobStatus from,
            @Param("to") JobStatus to,
            @Param("pendingParents") int pendingParents,
            @Param("now") Instant now);

    /**
     * Workflow cancel: every job of the workflow that has not finished becomes CANCELLED.
     * Call it through {@link JobStateMachine#cancelWorkflow} only.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Job j
               set j.status = :to,
                   j.updatedAt = :now,
                   j.finishedAt = :now,
                   j.version = j.version + 1
             where j.workflowId = :workflowId
               and j.status in :from
            """)
    int updateStatusInWorkflow(
            @Param("workflowId") UUID workflowId,
            @Param("from") Collection<JobStatus> from,
            @Param("to") JobStatus to,
            @Param("now") Instant now);
}
