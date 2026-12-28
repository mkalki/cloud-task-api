package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * A cron expression read in one time zone. Spring's {@link CronExpression} does the arithmetic on
 * {@link ZonedDateTime}, so daylight saving changes are handled by the JDK time-zone rules.
 *
 * <p>The format is Spring's: six fields, {@code second minute hour day-of-month month day-of-week},
 * for example {@code 0 0 9 * * MON-FRI}.
 */
public final class CronSchedule {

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
        ZonedDateTime next = expression.next(ZonedDateTime.ofInstant(instant, zone));
        return next == null ? null : next.toInstant();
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
