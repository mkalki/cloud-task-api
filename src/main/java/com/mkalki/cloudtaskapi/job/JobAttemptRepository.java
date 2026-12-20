package com.mkalki.cloudtaskapi.job;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface JobAttemptRepository extends JpaRepository<JobAttempt, Long> {

    /**
     * A job's history in the order the attempts started. attempt_no alone is not enough: an admin retry
     * restarts it at 1. started_at puts the runs in time order, and the id keeps the rows of one run
     * (for example a FENCED late result after a WORKER_LOST) in the order they were written.
     */
    List<JobAttempt> findByJobIdOrderByStartedAtAscIdAsc(UUID jobId);

    /**
     * Deletes attempts that finished before the cutoff, but only those of one owner's jobs that are in
     * one of the given statuses (the finished ones, so a job that can still run keeps its history).
     * An attempt that is still running has no finished_at and is never deleted. Used by maintenance.cleanup.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from JobAttempt a
             where a.finishedAt < :cutoff
               and a.jobId in (select j.id from Job j
                                where j.ownerId = :ownerId and j.status in :statuses)
            """)
    int deleteOldAttemptsOfOwner(
            @Param("ownerId") Long ownerId,
            @Param("cutoff") Instant cutoff,
            @Param("statuses") Collection<JobStatus> statuses);

    /** Same for every owner. Only the admin-only GLOBAL scope of maintenance.cleanup may call it. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from JobAttempt a
             where a.finishedAt < :cutoff
               and a.jobId in (select j.id from Job j where j.status in :statuses)
            """)
    int deleteOldAttempts(
            @Param("cutoff") Instant cutoff,
            @Param("statuses") Collection<JobStatus> statuses);
}
