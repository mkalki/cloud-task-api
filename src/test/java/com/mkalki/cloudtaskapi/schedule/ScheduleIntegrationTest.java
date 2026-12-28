package com.mkalki.cloudtaskapi.schedule;

import com.jayway.jsonpath.JsonPath;
import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import com.mkalki.cloudtaskapi.scheduler.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Recurring schedules against real PostgreSQL and Redis, with a clock the test moves by hand. The scheduler timers
 * are off (src/test/resources/application.properties): the tests call {@link ScheduleFirer#fireDue()} themselves.
 * "Two scheduler instances" is several threads calling the same method at the same instant. They share nothing but
 * the database, which is the same as separate JVMs.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ScheduleIntegrationTest.ScheduleClockConfig.class)
@TestPropertySource(properties = {
        "cloudtask.schedules.max-per-user=3",
        // Above the 15 jobs of the multi-instance test, low enough to reach in the active-limit test.
        "cloudtask.jobs.max-active-per-user=20"
})
class ScheduleIntegrationTest extends JobApiTestSupport {

    @TestConfiguration
    static class ScheduleClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2025-06-10T12:00:00Z"));
        }
    }

    private static final String EVERY_MINUTE = "0 * * * * *";

    @Autowired
    private MutableClock clock;
    @Autowired
    private ScheduleFirer firer;

    private String token;

    @BeforeEach
    void cleanSlate() throws Exception {
        clock.set(Instant.parse("2025-06-10T12:00:00Z"));
        jdbc.update("delete from recurring_schedules");
        jdbc.update("delete from jobs");
        token = registerAndLogin("cron");
    }

    // ---------- API ----------

    @Test
    void createListAndDeleteAScheduleWithItsFirstFireTime() throws Exception {
        String body = scheduleBody("demo.work", "0 0 9 * * *", "Europe/Berlin");

        String response = createSchedule(token, body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.cron").value("0 0 9 * * *"))
                .andExpect(jsonPath("$.timezone").value("Europe/Berlin"))
                .andExpect(jsonPath("$.priority").value(5))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(response, "$.id");
        // 12:00Z on 10 June is 14:00 in Berlin, so the next 09:00 is the next day: 07:00Z (CEST).
        assertThat(Instant.parse(JsonPath.read(response, "$.nextFireAt"))).isEqualTo(Instant.parse("2025-06-11T07:00:00Z"));

        mockMvc.perform(get("/api/v1/schedules").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(id));

        mockMvc.perform(delete("/api/v1/schedules/" + id).header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/schedules").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void theTimezoneDefaultsToUtc() throws Exception {
        createSchedule(token, """
                {"type": "demo.work", "cron": "0 0 9 * * *"}
                """)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.timezone").value("UTC"));
    }

    @Test
    void anInvalidCronIsA400() throws Exception {
        createSchedule(token, scheduleBody("demo.work", "not a cron", "UTC")).andExpect(status().isBadRequest());
        createSchedule(token, scheduleBody("demo.work", "* * * * *", "UTC")).andExpect(status().isBadRequest());
        createSchedule(token, """
                {"type": "demo.work", "timezone": "UTC"}
                """).andExpect(status().isBadRequest());
        assertThat(scheduleCount()).isZero();
    }

    @Test
    void anInvalidTimezoneIsA400() throws Exception {
        createSchedule(token, scheduleBody("demo.work", "0 0 9 * * *", "Mars/Olympus")).andExpect(status().isBadRequest());
        createSchedule(token, scheduleBody("demo.work", "0 0 9 * * *", "+02:00")).andExpect(status().isBadRequest());
        assertThat(scheduleCount()).isZero();
    }

    @Test
    void aCronThatFiresMoreOftenThanOncePerMinuteIsA400() throws Exception {
        createSchedule(token, scheduleBody("demo.work", "* * * * * *", "UTC")).andExpect(status().isBadRequest());
        createSchedule(token, scheduleBody("demo.work", "0/10 * * * * *", "UTC")).andExpect(status().isBadRequest());
        createSchedule(token, scheduleBody("demo.work", EVERY_MINUTE, "UTC")).andExpect(status().isCreated());
    }

    @Test
    void aCronThatNeverFiresIsA400() throws Exception {
        createSchedule(token, scheduleBody("demo.work", "0 0 0 30 2 *", "UTC")).andExpect(status().isBadRequest());
    }

    @Test
    void anUnknownJobTypeIsA400AtCreateTime() throws Exception {
        createSchedule(token, scheduleBody("no.such.type", "0 0 9 * * *", "UTC")).andExpect(status().isBadRequest());
    }

    @Test
    void requestsWithoutATokenAreRejected() throws Exception {
        mockMvc.perform(post("/api/v1/schedules").contentType(MediaType.APPLICATION_JSON)
                        .content(scheduleBody("demo.work", "0 0 9 * * *", "UTC")))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/api/v1/schedules")).andExpect(status().is4xxClientError());
    }

    @Test
    void aUserCannotSeeOrDeleteAnotherUsersSchedule() throws Exception {
        String otherToken = registerAndLogin("other");
        String id = createOk(token, "0 0 9 * * *");

        mockMvc.perform(get("/api/v1/schedules").header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(delete("/api/v1/schedules/" + id).header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());
        assertThat(scheduleCount()).as("the schedule is still there").isEqualTo(1);

        mockMvc.perform(delete("/api/v1/schedules/" + UUID.randomUUID()).header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
    }

    @Test
    void aUserCannotCreateMoreSchedulesThanTheCap() throws Exception {
        for (int i = 0; i < 3; i++) {
            createOk(token, "0 0 9 * * *");
        }

        createSchedule(token, scheduleBody("demo.work", "0 0 9 * * *", "UTC")).andExpect(status().isTooManyRequests());

        String otherToken = registerAndLogin("other");
        createSchedule(otherToken, scheduleBody("demo.work", "0 0 9 * * *", "UTC")).andExpect(status().isCreated());
    }

    // ---------- firing ----------

    @Test
    void aJobIsCreatedForTheOwnerWhenTheScheduleIsDue() throws Exception {
        createOk(token, EVERY_MINUTE);
        assertThat(firer.fireDue()).as("not due yet").isEmpty();

        clock.advance(Duration.ofMinutes(1));
        List<UUID> created = firer.fireDue();

        assertThat(created).hasSize(1);
        assertThat(jobCountFor(token)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from jobs where id = ?", String.class, created.get(0)))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select type from jobs where id = ?", String.class, created.get(0)))
                .isEqualTo("demo.work");
        assertThat(fireCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from schedule_fires where job_id is not null", Long.class))
                .isEqualTo(1);
        assertThat(firer.fireDue()).as("the same fire is not repeated").isEmpty();
    }

    @Test
    void severalSchedulerInstancesPollingAtOnceCreateExactlyOneJobPerFireTime() throws Exception {
        for (int i = 0; i < 3; i++) {
            createOk(token, EVERY_MINUTE);
        }

        for (int minute = 1; minute <= 5; minute++) {
            clock.advance(Duration.ofMinutes(1));
            List<UUID> created = pollConcurrently(4);

            assertThat(created).as("minute %d: one job per schedule", minute).hasSize(3).doesNotHaveDuplicates();
            assertThat(jobCountFor(token)).isEqualTo(3L * minute);
            assertThat(fireCount()).isEqualTo(3L * minute);
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from (select schedule_id, fire_time from schedule_fires
                                       group by schedule_id, fire_time having count(*) > 1) d
                """, Long.class)).isZero();
    }

    @Test
    void theDatabaseRefusesASecondClaimOfTheSameFire() throws Exception {
        UUID scheduleId = UUID.fromString(createOk(token, EVERY_MINUTE));
        Instant fire = Instant.parse("2025-06-10T12:01:00Z");
        ScheduleFireStore store = new ScheduleFireStore(jdbc);

        assertThat(store.claim(scheduleId, fire, clock.instant())).isTrue();
        assertThat(store.claim(scheduleId, fire, clock.instant())).isFalse();
        assertThat(store.claim(scheduleId, fire.plusSeconds(60), clock.instant())).as("another time").isTrue();
    }

    @Test
    void oneDayOfDowntimeProducesOneCatchUpJobNotOnePerMissedMinute() throws Exception {
        String id = createOk(token, EVERY_MINUTE);

        clock.advance(Duration.ofDays(1).plusSeconds(30));
        List<UUID> created = firer.fireDue();

        assertThat(created).hasSize(1);
        assertThat(jobCountFor(token)).isEqualTo(1);
        Instant fireTime = jdbc.queryForObject("select fire_time from schedule_fires", Timestamp.class).toInstant();
        assertThat(fireTime).as("the latest missed minute").isEqualTo(Instant.parse("2025-06-11T12:00:00Z"));
        Instant next = jdbc.queryForObject(
                "select next_fire_at from recurring_schedules where id = ?", Timestamp.class, UUID.fromString(id)).toInstant();
        assertThat(next).as("the next fire is in the future").isEqualTo(Instant.parse("2025-06-11T12:01:00Z"));

        assertThat(firer.fireDue()).as("a second poll does nothing").isEmpty();
        assertThat(jobCountFor(token)).isEqualTo(1);

        clock.advance(Duration.ofMinutes(1));
        assertThat(firer.fireDue()).as("normal firing resumes").hasSize(1);
        assertThat(jobCountFor(token)).isEqualTo(2);
    }

    @Test
    void aDailyScheduleInBerlinFiresAt0900LocalTimeBeforeAndAfterTheSpringForwardChange() throws Exception {
        clock.set(Instant.parse("2025-03-29T12:00:00Z"));
        String id = createSchedule(token, scheduleBody("demo.work", "0 0 9 * * *", "Europe/Berlin"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID scheduleId = UUID.fromString(JsonPath.read(id, "$.id"));

        // 09:00 CET on 30 March does not happen yet: the clocks change at 02:00 that night, so 09:00 is CEST.
        assertThat(nextFireAt(scheduleId)).isEqualTo(Instant.parse("2025-03-30T07:00:00Z"));
        clock.set(Instant.parse("2025-03-30T06:59:59Z"));
        assertThat(firer.fireDue()).isEmpty();
        clock.set(Instant.parse("2025-03-30T07:00:00Z"));
        assertThat(firer.fireDue()).hasSize(1);

        assertThat(nextFireAt(scheduleId)).as("23 hours later, still 09:00 local").isEqualTo(Instant.parse("2025-03-31T07:00:00Z"));
        assertThat(jdbc.queryForObject("select fire_time from schedule_fires", Timestamp.class).toInstant())
                .isEqualTo(Instant.parse("2025-03-30T07:00:00Z"));
    }

    @Test
    void aFireClaimedByAnInstanceThatDiedBeforeCreatingTheJobIsCompletedOnceByALaterPoll() throws Exception {
        UUID scheduleId = UUID.fromString(createOk(token, EVERY_MINUTE));
        clock.advance(Duration.ofMinutes(1));
        Instant fire = Instant.parse("2025-06-10T12:01:00Z");
        // What the winning instance committed before it died: the claim and the new next_fire_at, but no job.
        new ScheduleFireStore(jdbc).claim(scheduleId, fire, clock.instant());
        jdbc.update("update recurring_schedules set next_fire_at = ?, last_fire_at = ? where id = ?",
                Timestamp.from(fire.plusSeconds(60)), Timestamp.from(fire), scheduleId);

        assertThat(firer.fireDue()).as("too young to be taken over").isEmpty();
        assertThat(jobCountFor(token)).isZero();

        clock.advance(Duration.ofSeconds(31));
        firer.fireDue();
        assertThat(jobCountFor(token)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select job_id from schedule_fires", UUID.class)).isNotNull();

        clock.advance(Duration.ofSeconds(1));
        firer.fireDue();
        assertThat(jobCountFor(token)).as("repaired once, not again").isEqualTo(1);
    }

    @Test
    void deletingAScheduleStopsFiringAndKeepsTheJobsItCreated() throws Exception {
        String id = createOk(token, EVERY_MINUTE);
        clock.advance(Duration.ofMinutes(1));
        firer.fireDue();
        assertThat(jobCountFor(token)).isEqualTo(1);

        mockMvc.perform(delete("/api/v1/schedules/" + id).header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
        clock.advance(Duration.ofMinutes(5));

        assertThat(firer.fireDue()).isEmpty();
        assertThat(jobCountFor(token)).isEqualTo(1);
        assertThat(fireCount()).as("the fire records go with the schedule").isZero();
    }

    // ---------- F9 audit ----------

    @Test
    void concurrentCreatesFromOneUserNeverPassTheScheduleCap() throws Exception {
        // Not more than the test Hikari pool (5): each waiting create holds a connection while it waits for the row lock.
        int attempts = 5;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> statuses = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            statuses.add(pool.submit(() -> {
                go.await();
                return createSchedule(token, scheduleBody("demo.work", "0 0 9 * * *", "UTC"))
                        .andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        List<Integer> codes = new ArrayList<>();
        for (Future<Integer> status : statuses) {
            codes.add(status.get());
        }
        pool.shutdown();

        assertThat(codes).filteredOn(code -> code == 201).hasSize(3);
        assertThat(codes).filteredOn(code -> code == 429).hasSize(attempts - 3);
        assertThat(scheduleCount()).isEqualTo(3);
    }

    @Test
    void aDailyTimeThatHappensTwiceOnTheFallBackNightFiresOnce() throws Exception {
        // Berlin goes back from 03:00 CEST to 02:00 CET on 2025-10-26, so 02:30 happens at 00:30Z and at 01:30Z.
        clock.set(Instant.parse("2025-10-25T12:00:00Z"));
        UUID scheduleId = UUID.fromString(JsonPath.read(
                createSchedule(token, scheduleBody("demo.work", "0 30 2 * * *", "Europe/Berlin"))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(), "$.id"));
        assertThat(nextFireAt(scheduleId)).isEqualTo(Instant.parse("2025-10-26T00:30:00Z"));

        clock.set(Instant.parse("2025-10-26T00:30:00Z"));
        assertThat(firer.fireDue()).hasSize(1);
        clock.set(Instant.parse("2025-10-26T01:30:00Z"));
        assertThat(firer.fireDue()).as("the second 02:30 is not a new fire").isEmpty();

        assertThat(jobCountFor(token)).isEqualTo(1);
        assertThat(nextFireAt(scheduleId)).isEqualTo(Instant.parse("2025-10-27T01:30:00Z"));
    }

    @Test
    void aDailyTimeInsideTheSpringForwardGapFiresOnceThatDayAfterTheGap() throws Exception {
        // 02:30 does not exist in Berlin on 2025-03-30 (02:00 CET jumps to 03:00 CEST). It fires at 03:30 CEST.
        clock.set(Instant.parse("2025-03-29T12:00:00Z"));
        UUID scheduleId = UUID.fromString(JsonPath.read(
                createSchedule(token, scheduleBody("demo.work", "0 30 2 * * *", "Europe/Berlin"))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(), "$.id"));

        assertThat(nextFireAt(scheduleId)).isEqualTo(Instant.parse("2025-03-30T01:30:00Z"));
        clock.set(Instant.parse("2025-03-30T01:30:00Z"));
        assertThat(firer.fireDue()).hasSize(1);
        assertThat(nextFireAt(scheduleId)).isEqualTo(Instant.parse("2025-03-31T00:30:00Z"));
    }

    @Test
    void aFireAtTheActiveJobLimitIsRecordedAsSkippedAndNotRetried() throws Exception {
        UUID scheduleId = UUID.fromString(createOk(token, EVERY_MINUTE));
        for (int i = 0; i < 20; i++) {
            submitOk(token, DEMO_JOB);
        }

        clock.advance(Duration.ofMinutes(1));
        assertThat(firer.fireDue()).isEmpty();
        assertThat(jdbc.queryForObject("select skipped_reason from schedule_fires", String.class))
                .contains("Active job limit");

        clock.advance(Duration.ofSeconds(31));
        firer.fireDue();
        assertThat(jobCountFor(token)).as("no retry loop for a skipped fire").isEqualTo(20);
        assertThat(fireCount()).isEqualTo(1);
        assertThat(nextFireAt(scheduleId)).as("the schedule keeps going").isEqualTo(Instant.parse("2025-06-10T12:02:00Z"));
    }

    @Test
    void aGlobalCleanupScheduleNeedsAdminAtCreateTimeAndAgainAtFireTime() throws Exception {
        String globalCleanup = """
                {"type": "maintenance.cleanup", "payload": {"scope": "GLOBAL"}, "cron": "%s", "timezone": "UTC"}
                """.formatted(EVERY_MINUTE);
        createSchedule(token, globalCleanup).andExpect(status().isForbidden());

        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(token));
        createSchedule(token, globalCleanup).andExpect(status().isCreated());

        jdbc.update("update users set role = 'USER' where id = ?", userIdOf(token));
        clock.advance(Duration.ofMinutes(1));

        assertThat(firer.fireDue()).isEmpty();
        assertThat(jobCountFor(token)).isZero();
        assertThat(jdbc.queryForObject("select skipped_reason from schedule_fires", String.class))
                .contains("requires the ADMIN role");
    }

    @Test
    void aFireWhoseJobIsStillMissingAfterTheRepairWindowIsGivenUpNotLeftOpen() throws Exception {
        // Daily, so the poll below has no new fire of its own to create.
        UUID scheduleId = UUID.fromString(createOk(token, "0 1 12 * * *"));
        Instant fire = Instant.parse("2025-06-10T12:01:00Z");
        clock.set(fire);
        new ScheduleFireStore(jdbc).claim(scheduleId, fire, clock.instant());
        jdbc.update("update recurring_schedules set next_fire_at = ?, last_fire_at = ? where id = ?",
                Timestamp.from(fire.plus(Duration.ofDays(1))), Timestamp.from(fire), scheduleId);

        clock.advance(Duration.ofMinutes(10).plusSeconds(1));
        firer.fireDue();

        assertThat(jobCountFor(token)).isZero();
        assertThat(jdbc.queryForObject("select skipped_reason from schedule_fires", String.class))
                .isEqualTo(ScheduleFirer.ABANDONED_REASON);
        assertThat(jdbc.queryForObject(
                "select count(*) from schedule_fires where job_id is null and skipped_reason is null", Long.class))
                .isZero();
    }

    // ---------- helpers ----------

    private List<UUID> pollConcurrently(int instances) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(instances);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<UUID>>> futures = new ArrayList<>();
        for (int i = 0; i < instances; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return firer.fireDue();
            }));
        }
        go.countDown();
        List<UUID> all = new ArrayList<>();
        for (Future<List<UUID>> future : futures) {
            all.addAll(future.get());
        }
        pool.shutdown();
        return all;
    }

    private String scheduleBody(String type, String cron, String timezone) {
        return """
                {"type": "%s", "payload": {"durationMs": 10}, "cron": "%s", "timezone": "%s"}
                """.formatted(type, cron, timezone);
    }

    private ResultActions createSchedule(String bearer, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/schedules")
                .header("Authorization", "Bearer " + bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String createOk(String bearer, String cron) throws Exception {
        String response = createSchedule(bearer, scheduleBody("demo.work", cron, "UTC"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.id");
    }

    private long scheduleCount() {
        return jdbc.queryForObject("select count(*) from recurring_schedules", Long.class);
    }

    private long fireCount() {
        return jdbc.queryForObject("select count(*) from schedule_fires", Long.class);
    }

    private Instant nextFireAt(UUID scheduleId) {
        return jdbc.queryForObject(
                "select next_fire_at from recurring_schedules where id = ?", Timestamp.class, scheduleId).toInstant();
    }
}
