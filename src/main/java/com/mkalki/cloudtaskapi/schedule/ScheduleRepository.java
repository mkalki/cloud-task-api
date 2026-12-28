package com.mkalki.cloudtaskapi.schedule;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScheduleRepository extends JpaRepository<RecurringSchedule, UUID> {

    Optional<RecurringSchedule> findByIdAndOwnerId(UUID id, Long ownerId);

    List<RecurringSchedule> findByOwnerIdOrderByCreatedAtAscIdAsc(Long ownerId);

    long countByOwnerId(Long ownerId);

    /** Served by idx_recurring_schedules_next_fire. */
    List<RecurringSchedule> findByNextFireAtLessThanEqualOrderByNextFireAtAsc(Instant now, Limit limit);

    /**
     * Locks the owner's user row until the surrounding transaction ends, so two creates from one user
     * cannot both count 19 schedules and both insert the 20th.
     */
    @Query(value = "select id from users where id = :ownerId for update", nativeQuery = true)
    Optional<Long> lockOwner(@Param("ownerId") Long ownerId);

    /**
     * Moves the schedule from the fire it was read at to the next one. Matches no row when another
     * instance already advanced it (returns 0).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            update recurring_schedules
               set next_fire_at = :next,
                   last_fire_at = :fired
             where id = :id
               and next_fire_at = :expected
            """, nativeQuery = true)
    int advance(@Param("id") UUID id,
                @Param("expected") Instant expected,
                @Param("next") Instant next,
                @Param("fired") Instant fired);
}
