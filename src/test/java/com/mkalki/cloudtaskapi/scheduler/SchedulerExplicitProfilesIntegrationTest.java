package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.worker.AdminWorkerController;
import com.mkalki.cloudtaskapi.worker.Worker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Compose sets SPRING_PROFILES_ACTIVE=api,scheduler on the app service, because setting the variable
 * replaces the default. This is the same setup: profiles named explicitly, real timers.
 * The scheduler must still run, the API must be there, and no worker may start.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"api", "scheduler"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "cloudtask.scheduler.enabled=true",
        "cloudtask.scheduler.poll-interval=PT0.1S"
})
class SchedulerExplicitProfilesIntegrationTest extends JobApiTestSupport {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void withTheProfilesSetExplicitlyTheAppStillPromotesJobsAndRunsNoWorker() throws Exception {
        assertThat(context.getEnvironment().getActiveProfiles()).containsExactlyInAnyOrder("api", "scheduler");
        assertThat(context.getBeanNamesForType(Worker.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AdminWorkerController.class)).hasSize(1);

        String token = registerAndLogin("explicit");
        UUID id = UUID.fromString(submitOk(token, DEMO_JOB));

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("select status from jobs where id = ?", String.class, id))
                        .isEqualTo("QUEUED"));
        assertThat(redis.opsForZSet().score(RedisKeys.READY, id.toString())).isNotNull();
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id))
                .as("nobody claims it: this process has no worker")
                .isZero();
    }
}
