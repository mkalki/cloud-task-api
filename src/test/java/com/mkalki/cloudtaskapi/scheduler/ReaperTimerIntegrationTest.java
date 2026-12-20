package com.mkalki.cloudtaskapi.scheduler;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The real reaper timer, with no profile set (the default api,scheduler applies). Nobody calls the reaper here. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "cloudtask.scheduler.enabled=true",
        "cloudtask.scheduler.poll-interval=PT0.1S",
        "cloudtask.scheduler.reaper-interval=PT0.2S"
})
class ReaperTimerIntegrationTest extends JobApiTestSupport {

    @Test
    void theReaperTimerRecoversARunWhoseWorkerVanishedWithoutAnyoneCallingIt() throws Exception {
        String token = registerAndLogin("reaper-timer");
        UUID id = UUID.fromString(submitOk(token, DEMO_JOB));
        jdbc.update("""
                update jobs set status = 'RUNNING', attempt = 1, locked_by = 'ghost-worker',
                                started_at = now() - interval '1 minute',
                                lease_expires_at = now() - interval '10 seconds'
                 where id = ?
                """, id);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            List<String> outcomes = jdbc.queryForList(
                    "select outcome from job_attempts where job_id = ?", String.class, id);
            assertThat(outcomes).containsExactly("WORKER_LOST");
        });
        assertThat(jdbc.queryForObject("select status from jobs where id = ?", String.class, id))
                .isIn("PENDING", "QUEUED");
    }
}
