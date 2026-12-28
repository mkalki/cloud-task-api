package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * A cron expression read in one time zone.
 *
 * <p>The cron is matched against the wall-clock time ({@link LocalDateTime}) of the zone, and the JDK then turns that
 * wall-clock time into an instant. This gives one simple rule for daylight saving: <b>every matching wall-clock time
 * fires once</b>.
 * <ul>
 *   <li>Spring forward (the clocks jump 02:00 to 03:00): 02:30 does not exist that day. The JDK moves it forward by
 *       the length of the gap, so the fire happens at 03:30 that day. Spring's own ZonedDateTime arithmetic would skip
 *       the day instead.</li>
 *   <li>Fall back (03:00 goes back to 02:00): 02:30 happens twice. It fires at the first one only. The next search
 *       starts from 02:30 wall-clock time, so the second 02:30 is not a new match. Spring's ZonedDateTime arithmetic
 *       would fire a daily job twice, one hour apart.</li>
 * </ul>
 *
 * <p>The format is Spring's: six fields, {@code second minute hour day-of-month month day-of-week},
 * for example {@code 0 0 9 * * MON-FRI}.
 */
public final class CronSchedule {

    /**
     * How many wall-clock matches {@link #nextAfter} tries before it gives up. Only a match that maps to an instant at
     * or before the reference instant is retried (inside an overlap), so two or three tries are always enough.
     */
    private static final int MAX_TRIES = 4;

    private final CronExpression expression;
    private final ZoneId zone;

    private CronSchedule(CronExpression expression, ZoneId zone) {
        this.expression = expression;
        this.zone = zone;
    }

    /** @throws InvalidJobRequestException when the cron expression or the time zone is not valid */
    public static CronSchedule parse(String cron, String timezone) {
        return new CronSchedule(parseCron(cron), parseZone(timezone));
    }

    /**
     * The first occurrence strictly after {@code instant}, or null when the expression never fires again
     * (for example February 30th).
     */
    public Instant nextAfter(Instant instant) {
        LocalDateTime wallClock = LocalDateTime.ofInstant(instant, zone);
        for (int i = 0; i < MAX_TRIES; i++) {
            LocalDateTime match = expression.next(wallClock);
            if (match == null) {
                return null;
            }
            // In a gap the JDK moves the time forward by the gap length; in an overlap it picks the earlier offset.
            ZonedDateTime fire = ZonedDateTime.ofLocal(match, zone, null);
            if (fire.toInstant().isAfter(instant)) {
                return fire.toInstant();
            }
            // The reference instant is in the second half of an overlap (a schedule created there, for example),
            // and the first occurrence of this wall-clock time is already in the past. The second one is not.
            ZonedDateTime later = fire.withLaterOffsetAtOverlap();
            if (later.toInstant().isAfter(instant)) {
                return later.toInstant();
            }
            wallClock = match;
        }
        return null;
    }

    private static CronExpression parseCron(String cron) {
        if (cron == null || cron.isBlank()) {
            throw new InvalidJobRequestException("cron is required");
        }
        try {
            return CronExpression.parse(cron.trim());
        } catch (IllegalArgumentException e) {
            // The client's value is not echoed back.
            throw new InvalidJobRequestException(
                    "cron is not valid. Use six fields: second minute hour day-of-month month day-of-week, "
                            + "for example '0 0 9 * * MON-FRI'");
        }
    }

    /** Only region ids from the IANA database ("Europe/Berlin", "UTC"). Offsets such as "+02:00" have no DST rules. */
    private static ZoneId parseZone(String timezone) {
        if (timezone == null || !ZoneId.getAvailableZoneIds().contains(timezone.trim())) {
            throw new InvalidJobRequestException(
                    "timezone must be an IANA time zone id such as 'Europe/Berlin' or 'UTC'");
        }
        return ZoneId.of(timezone.trim());
    }
}
