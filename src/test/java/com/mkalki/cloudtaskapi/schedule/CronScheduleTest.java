package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CronScheduleTest {

    @Test
    void aDailyTimeKeepsItsLocalHourAcrossTheSpringForwardChange() {
        // Berlin switches from CET (UTC+1) to CEST (UTC+2) on 2025-03-30 at 02:00 local.
        CronSchedule nineInBerlin = CronSchedule.parse("0 0 9 * * *", "Europe/Berlin");

        Instant beforeChange = nineInBerlin.nextAfter(Instant.parse("2025-03-29T00:00:00Z"));
        Instant afterChange = nineInBerlin.nextAfter(beforeChange);

        assertThat(beforeChange).isEqualTo(Instant.parse("2025-03-29T08:00:00Z"));
        assertThat(afterChange).as("09:00 CEST is 07:00Z, only 23 hours later").isEqualTo(Instant.parse("2025-03-30T07:00:00Z"));
    }

    @Test
    void aDailyTimeKeepsItsLocalHourAcrossTheFallBackChange() {
        // Berlin switches back from CEST to CET on 2025-10-26 at 03:00 local.
        CronSchedule nineInBerlin = CronSchedule.parse("0 0 9 * * *", "Europe/Berlin");

        Instant beforeChange = nineInBerlin.nextAfter(Instant.parse("2025-10-25T00:00:00Z"));
        Instant afterChange = nineInBerlin.nextAfter(beforeChange);

        assertThat(beforeChange).isEqualTo(Instant.parse("2025-10-25T07:00:00Z"));
        assertThat(afterChange).as("09:00 CET is 08:00Z, 25 hours later").isEqualTo(Instant.parse("2025-10-26T08:00:00Z"));
    }

    @Test
    void aTimeInsideTheSkippedHourFiresOnceThatDayAndNeverTwice() {
        // 02:30 does not exist in Berlin on 2025-03-30.
        CronSchedule cron = CronSchedule.parse("0 30 2 * * *", "Europe/Berlin");

        Instant first = cron.nextAfter(Instant.parse("2025-03-29T12:00:00Z"));
        Instant second = cron.nextAfter(first);
        Instant third = cron.nextAfter(second);

        assertThat(first).isAfter(Instant.parse("2025-03-29T12:00:00Z"));
        assertThat(java.time.Duration.between(first, second)).isBetween(
                java.time.Duration.ofHours(22), java.time.Duration.ofHours(26));
        assertThat(java.time.Duration.between(second, third)).isBetween(
                java.time.Duration.ofHours(22), java.time.Duration.ofHours(26));
    }

    @Test
    void theSameCronIsReadInTheGivenZone() {
        Instant after = Instant.parse("2025-05-31T12:00:00Z");

        Instant utc = CronSchedule.parse("0 0 9 * * *", "UTC").nextAfter(after);
        Instant tokyo = CronSchedule.parse("0 0 9 * * *", "Asia/Tokyo").nextAfter(after);

        assertThat(utc).isEqualTo(Instant.parse("2025-06-01T09:00:00Z"));
        assertThat(tokyo).as("09:00 JST is UTC+9").isEqualTo(Instant.parse("2025-06-01T00:00:00Z"));
    }

    @Test
    void anInvalidCronIsRejected() {
        assertThatThrownBy(() -> CronSchedule.parse("not a cron", "UTC"))
                .isInstanceOf(InvalidJobRequestException.class);
        assertThatThrownBy(() -> CronSchedule.parse("* * * * *", "UTC"))
                .as("five fields: Spring needs six")
                .isInstanceOf(InvalidJobRequestException.class);
        assertThatThrownBy(() -> CronSchedule.parse("", "UTC"))
                .isInstanceOf(InvalidJobRequestException.class);
    }

    @Test
    void onlyIanaRegionIdsAreAcceptedAsTimeZones() {
        assertThatThrownBy(() -> CronSchedule.parse("0 0 9 * * *", "Mars/Olympus"))
                .isInstanceOf(InvalidJobRequestException.class);
        assertThatThrownBy(() -> CronSchedule.parse("0 0 9 * * *", "+02:00"))
                .isInstanceOf(InvalidJobRequestException.class);
        assertThatThrownBy(() -> CronSchedule.parse("0 0 9 * * *", null))
                .isInstanceOf(InvalidJobRequestException.class);
    }
}
