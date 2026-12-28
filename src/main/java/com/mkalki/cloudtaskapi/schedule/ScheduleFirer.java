package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.job.JobService;
import com.mkalki.cloudtaskapi.job.SubmitResult;
import com.mkalki.cloudtaskapi.job.dto.CreateJobRequest;
import com.mkalki.cloudtaskapi.job.exception.ActiveJobLimitExceededException;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.JobForbiddenException;
import com.mkalki.cloudtaskapi.job.exception.PayloadTooLargeException;
import com.mkalki.cloudtaskapi.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * One poll of the recurring schedules. Safe to run in several scheduler instances at the same time (ADR 012).
 *
 * <p>For a due schedule, one short transaction does two things: it inserts the row
 * {@code schedule_fires (schedule_id, fire_time)} and moves {@code next_fire_at} forward. The unique constraint
 * lets only one instance insert that row. Only that instance then submits the job, through the normal submit path.
 * The other instances see a conflict and do nothing.
 *
 * <p>Missed-run policy: if several fire times have passed (the system was down), only the latest one fires, and
 * {@code next_fire_at} jumps to the first time after now. A day of downtime on an every-minute schedule makes
 * one job, not 1440.
 *
 * <p>If the process dies after the claim and before the job exists, the fire row has no job. Later polls create
 * it, using an Idempotency-Key derived from the fire, so a job is never created twice.
 */
@Service
@Profile("scheduler")
public class ScheduleFirer {

    private static final Logger log = LoggerFactory.getLogger(ScheduleFirer.class);

    static final String ABANDONED_REASON = "job not created within the repair window";

    private final ScheduleRepository scheduleRepository;
    private final ScheduleFireStore fireStore;
    private final JobService jobService;
    private final UserRepository userRepository;
    private final ScheduleProperties properties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ScheduleFirer(
            ScheduleRepository scheduleRepository,
            ScheduleFireStore fireStore,
            JobService jobService,
            UserRepository userRepository,
            ScheduleProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.scheduleRepository = scheduleRepository;
        this.fireStore = fireStore;
        this.jobService = jobService;
        this.userRepository = userRepository;
        this.properties = properties;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** @return the ids of the jobs this call created for fires it won */
    public List<UUID> fireDue() {
        Instant now = clock.instant();
        List<UUID> created = new ArrayList<>();
        List<RecurringSchedule> due = scheduleRepository
                .findByNextFireAtLessThanEqualOrderByNextFireAtAsc(now, Limit.of(properties.batchSize()));
        for (RecurringSchedule schedule : due) {
            try {
                fireOne(schedule, now).ifPresent(created::add);
            } catch (RuntimeException e) {
                // The claim is in its own transaction, so a failure here leaves either nothing or an open fire
                // that repairOpenFires() finishes. The next poll tries again.
                log.warn("could not fire scheduleId={}, will retry: {}", schedule.getId(), e.toString());
            }
        }
        repairOpenFires(now);
        return created;
    }

    private Optional<UUID> fireOne(RecurringSchedule schedule, Instant now) {
        CronSchedule cron = CronSchedule.parse(schedule.getCron(), schedule.getTimezone());

        Instant expected = schedule.getNextFireAt();
        Instant fireTime = expected;
        Instant next = cron.nextAfter(fireTime);
        int missed = 0;
        while (next != null && !next.isAfter(now)) {
            fireTime = next;
            next = cron.nextAfter(fireTime);
            missed++;
        }
        if (next == null) {
            throw new IllegalStateException("cron has no occurrence after " + fireTime);
        }
        Instant nextFireAt = next;
        Instant firedAt = fireTime;

        boolean won = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (!fireStore.claim(schedule.getId(), firedAt, now)) {
                return false;
            }
            // Matches no row when another instance already advanced this schedule to a different fire time
            // (its clock was a little later than ours). Then our claim must not stay either.
            if (scheduleRepository.advance(schedule.getId(), expected, nextFireAt, firedAt) == 0) {
                status.setRollbackOnly();
                return false;
            }
            return true;
        }));
        if (!won) {
            return Optional.empty();
        }

        if (missed > 0) {
            log.info("schedule catch-up scheduleId={} fireTime={} skippedFires={}", schedule.getId(), fireTime, missed);
        }
        return createJob(schedule, fireTime);
    }

    /** Creates the job of a fire this instance owns. Retried by {@link #repairOpenFires} if it fails. */
    private Optional<UUID> createJob(RecurringSchedule schedule, Instant fireTime) {
        boolean admin = userRepository.findById(schedule.getOwnerId())
                .map(user -> user.getRole() == Role.ADMIN)
                .orElse(false);
        CreateJobRequest request = new CreateJobRequest(
                schedule.getType(), schedule.getPayload(), schedule.getPriority(), null, null, null, null);
        String key = "schedule:" + schedule.getId() + ":" + fireTime.toEpochMilli();

        try {
            SubmitResult result = jobService.submitForOwner(schedule.getOwnerId(), admin, request, key);
            fireStore.attachJob(schedule.getId(), fireTime, result.job().id());
            log.info("schedule fired scheduleId={} fireTime={} jobId={} type={}",
                    schedule.getId(), fireTime, result.job().id(), schedule.getType());
            return Optional.of(result.job().id());
        } catch (ActiveJobLimitExceededException | InvalidJobRequestException
                 | JobForbiddenException | PayloadTooLargeException e) {
            // Retrying cannot help (or should not happen every second), so this fire is recorded as skipped.
            fireStore.markSkipped(schedule.getId(), fireTime, e.getMessage());
            log.warn("schedule fire skipped scheduleId={} fireTime={} reason={}",
                    schedule.getId(), fireTime, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Fires that were claimed but have no job, because the instance that claimed them died or the submit failed
     * with a database error. Only fires older than {@code repairAfter} are taken, so a healthy instance in the
     * middle of its own submit is left alone. If the two still meet, the Idempotency-Key makes the second submit
     * return the first job.
     */
    private void repairOpenFires(Instant now) {
        Instant windowStart = now.minus(properties.repairWindow());
        // A fire that could not get its job for the whole window (the database kept failing the submit) is recorded
        // as skipped. Without this it would stay open, unseen, for ever.
        int abandoned = fireStore.abandonOpenBefore(windowStart, ABANDONED_REASON);
        if (abandoned > 0) {
            log.warn("schedule fires given up count={} reason={}", abandoned, ABANDONED_REASON);
        }

        List<ScheduleFireStore.OpenFire> open = fireStore.findOpen(
                windowStart, now.minus(properties.repairAfter()), properties.batchSize());
        for (ScheduleFireStore.OpenFire fire : open) {
            try {
                scheduleRepository.findById(fire.scheduleId())
                        .ifPresent(schedule -> createJob(schedule, fire.fireTime()));
            } catch (RuntimeException e) {
                log.warn("could not repair open fire scheduleId={} fireTime={}, will retry: {}",
                        fire.scheduleId(), fire.fireTime(), e.toString());
            }
        }
    }
}
