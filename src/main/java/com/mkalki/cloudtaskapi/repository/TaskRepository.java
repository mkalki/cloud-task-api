package com.mkalki.cloudtaskapi.repository;

import com.mkalki.cloudtaskapi.entity.Task;
import com.mkalki.cloudtaskapi.enums.Status;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TaskRepository extends JpaRepository<Task, Long>,
        JpaSpecificationExecutor<Task> {
    Optional<Task> findByIdAndDeletedFalse(Long id);

    /** Rows of {status, count} for one owner's tasks that are not soft-deleted. Used by tasks.daily-digest. */
    @Query("""
            select t.status, count(t) from Task t
             where t.owner.id = :ownerId and t.deleted = false
             group by t.status
            """)
    List<Object[]> countByStatusForOwner(@Param("ownerId") Long ownerId);

    /** One owner's open tasks (not soft-deleted, in one of the given statuses) whose due date has passed. */
    @Query("""
            select count(t) from Task t
             where t.owner.id = :ownerId and t.deleted = false
               and t.status in :statuses and t.dueAt < :now
            """)
    long countOverdueForOwner(
            @Param("ownerId") Long ownerId,
            @Param("statuses") Collection<Status> statuses,
            @Param("now") LocalDateTime now);

    /** Hard-deletes one owner's tasks that were soft-deleted before the cutoff. Used by maintenance.cleanup. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from Task t
             where t.owner.id = :ownerId and t.deleted = true and t.deletedAt < :cutoff
            """)
    int hardDeleteSoftDeletedBefore(@Param("ownerId") Long ownerId, @Param("cutoff") LocalDateTime cutoff);

    /** Same for every owner. Only the admin-only GLOBAL scope of maintenance.cleanup may call it. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from Task t
             where t.deleted = true and t.deletedAt < :cutoff
            """)
    int hardDeleteAllSoftDeletedBefore(@Param("cutoff") LocalDateTime cutoff);
}
