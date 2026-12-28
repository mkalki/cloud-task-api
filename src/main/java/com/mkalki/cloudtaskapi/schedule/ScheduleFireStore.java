package com.mkalki.cloudtaskapi.schedule;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** SQL for schedule_fires. The unique constraint (schedule_id, fire_time) decides which instance owns a fire. */
@Repository
public class ScheduleFireStore {

    /** A fire that has no job yet. */
    public record OpenFire(long id, UUID scheduleId, Instant fireTime) {
    }

    private final JdbcTemplate jdbc;

    public ScheduleFireStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Tries to claim a fire.
     *
     * @return true when this call inserted the row. false when another instance already did: the insert waits
     *         for that instance's transaction, then does nothing.
     */
    public boolean claim(UUID scheduleId, Instant fireTime, Instant now) {
        int inserted = jdbc.update("""
                insert into schedule_fires (schedule_id, fire_time, created_at)
                values (?, ?, ?)
                on conflict (schedule_id, fire_time) do nothing
                """, scheduleId, Timestamp.from(fireTime), Timestamp.from(now));
        return inserted == 1;
    }

    public void attachJob(UUID scheduleId, Instant fireTime, UUID jobId) {
        // Clears skipped_reason: a slow submit can finish just after a poll gave the fire up. The job exists, so the
        // fire is not skipped.
        jdbc.update("update schedule_fires set job_id = ?, skipped_reason = null where schedule_id = ? and fire_time = ?",
                jobId, scheduleId, Timestamp.from(fireTime));
    }

    public void markSkipped(UUID scheduleId, Instant fireTime, String reason) {
        String shortReason = reason.length() > 200 ? reason.substring(0, 200) : reason;
        jdbc.update("update schedule_fires set skipped_reason = ? where schedule_id = ? and fire_time = ? and job_id is null",
                shortReason, scheduleId, Timestamp.from(fireTime));
    }

    /**
     * Gives up on fires claimed before {@code before} that still have no job: they get {@code skipped_reason}, so they
     * leave the open set (and the partial index) instead of staying there for ever. Served by idx_schedule_fires_orphans.
     *
     * @return how many fires were given up
     */
    public int abandonOpenBefore(Instant before, String reason) {
        return jdbc.update("""
                update schedule_fires
                   set skipped_reason = ?
                 where job_id is null
                   and skipped_reason is null
                   and created_at < ?
                """, reason, Timestamp.from(before));
    }

    /** Fires claimed between {@code from} and {@code to} whose job was never created. */
    public List<OpenFire> findOpen(Instant from, Instant to, int limit) {
        return jdbc.query("""
                select id, schedule_id, fire_time
                  from schedule_fires
                 where job_id is null
                   and skipped_reason is null
                   and created_at >= ?
                   and created_at <= ?
                 order by created_at
                 limit ?
                """,
                (rs, row) -> new OpenFire(
                        rs.getLong("id"),
                        rs.getObject("schedule_id", UUID.class),
                        rs.getTimestamp("fire_time").toInstant()),
                Timestamp.from(from), Timestamp.from(to), limit);
    }
}
