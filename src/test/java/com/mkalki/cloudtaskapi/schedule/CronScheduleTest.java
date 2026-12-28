package com.mkalki.cloudtaskapi.schedule;

import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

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
    void aTimeInsideTheSkippedHourFiresOnceThatDayAfterTheGap() {
        // 02:30 does not exist in Berlin on 2025-03-30: 02:00 CET jumps to 03:00 CEST. The fire moves to 03:30 CEST.
        CronSchedule cron = CronSchedule.parse("0 30 2 * * *", "Europe/Berlin");

        Instant first = cron.nextAfter(Instant.parse("2025-03-29T12:00:00Z"));
        Instant second = cron.nextAfter(first);

        assertThat(first).isEqualTo(Instant.parse("2025-03-30T01:30:00Z"));
        assertThat(second).as("back to 02:30 CEST the next day").isEqualTo(Instant.parse("2025-03-31T00:30:00Z"));
    }

    @Test
    void aTimeThatHappensTwiceOnTheFallBackNightFiresOnlyAtTheFirstOne() {
        // 2025-10-26: 03:00 CEST goes back to 02:00 CET, so 02:30 is 00:30Z and again 01:30Z.
        CronSchedule cron = CronSchedule.parse("0 30 2 * * *", "Europe/Berlin");

        Instant first = cron.nextAfter(Instant.parse("2025-10-25T12:00:00Z"));
        Instant second = cron.nextAfter(first);

        assertThat(first).isEqualTo(Instant.parse("2025-10-26T00:30:00Z"));
        assertThat(second).as("not 01:30Z the same night").isEqualTo(Instant.parse("2025-10-27T01:30:00Z"));
    }

    @Test
    void anHourlyCronFiresEachWallClockHourOnceAcrossBothChanges() {
        CronSchedule hourly = CronSchedule.parse("0 0 * * * *", "Europe/Berlin");

        // Spring forward: 01:00 CET, then 02:00 does not exist and becomes 03:00 CEST, then 04:00 CEST.
        Instant a = hourly.nextAfter(Instant.parse("2025-03-29T23:30:00Z"));
        Instant b = hourly.nextAfter(a);
        Instant c = hourly.nextAfter(b);
        assertThat(List.of(a, b, c)).containsExactly(
                Instant.parse("2025-03-30T00:00:00Z"),
                Instant.parse("2025-03-30T01:00:00Z"),
                Instant.parse("2025-03-30T02:00:00Z"));

        // Fall back: 02:00 CEST fires; the second 02:00 (CET) is the same wall-clock hour and does not; then 03:00 CET.
        Instant d = hourly.nextAfter(Instant.parse("2025-10-25T23:30:00Z"));
        Instant e = hourly.nextAfter(d);
        assertThat(List.of(d, e)).containsExactly(
                Instant.parse("2025-10-26T00:00:00Z"),
                Instant.parse("2025-10-26T02:00:00Z"));
    }

    @Test
    void aScheduleCreatedInTheSecondHalfOfTheOverlapFiresAtTheSecondOccurrence() {
        // 01:10Z is 02:10 CET, after the first 02:30 (00:30Z) has passed. The next 02:30 is 01:30Z.
        CronSchedule cron = CronSchedule.parse("0 30 2 * * *", "Europe/Berlin");

        assertThat(cron.nextAfter(Instant.parse("2025-10-26T01:10:00Z"))).isEqualTo(Instant.parse("2025-10-26T01:30:00Z"));
    }

    @Test
    void aroundBothChangesEveryFireIsLaterThanTheLastAndAtLeastAMinuteAfterIt() {
        String[] crons = {"0 * * * * *", "0 */15 * * * *", "0 0 * * * *", "0 30 2 * * *", "0 59 1,2,3 * * *"};
        String[][] windows = {
                {"2025-03-29T20:00:00Z", "2025-03-30T06:00:00Z"},
                {"2025-10-25T20:00:00Z", "2025-10-26T06:00:00Z"}};
        for (String expression : crons) {
            CronSchedule cron = CronSchedule.parse(expression, "Europe/Berlin");
            for (String[] window : windows) {
                Instant end = Instant.parse(window[1]);
                Instant previous = cron.nextAfter(Instant.parse(window[0]));
                while (previous.isBefore(end)) {
                    Instant next = cron.nextAfter(previous);
                    assertThat(next).as("%s after %s", expression, previous).isNotNull();
                    assertThat(Duration.between(previous, next))
                            .as("%s after %s", expression, previous)
                            .isGreaterThanOrEqualTo(Duration.ofMinutes(1));
                    previous = next;
                }
            }
        }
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
