package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F10 payload leak check (FR-10.2). A workflow whose jobs carry a personal value in the payload is submitted, run by a
 * real worker (one job fails for good, so the failure path runs too), cancelled and listed. The value must not
 * appear in the application log (our code logs at DEBUG here, so a debug line that prints a payload is caught),
 * in any Redis Pub/Sub event, in the audit log, in the attempt history, or in the admin views.
 */
@WorkerTestContext
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "logging.level.com.mkalki.cloudtaskapi=DEBUG")
class HardeningLeakIntegrationTest extends WorkflowTestSupport {

    private static final String SECRET = "secret-person-4f7c@example.com";

    @Autowired
    private RedisConnectionFactory connectionFactory;

    @Test
    void thePayloadNeverReachesLogsEventsAuditHistoryOrAdminViews(CapturedOutput output) throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.afterPropertiesSet();
        container.start();
        container.addMessageListener(
                (message, pattern) -> events.add(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(RedisKeys.JOB_EVENTS));
        try {
            String admin = registerAndLogin("leak-admin");
            jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));

            String note = ", \"note\": \"" + SECRET + "\"}";
            String ok = "{\"durationMs\": 0" + note;
            String failing = "{\"failProbability\": 1" + note;
            String response = submitWorkflowOk(token, diamond(
                    job("a", "demo.work", ok, 5, 1),
                    job("b", "demo.work", failing, 5, 1),
                    job("c", "demo.work", ok, 5, 1),
                    job("d", "demo.work", ok, 5, 1)));
            UUID b = jobIdOf(response, "b");
            UUID c = jobIdOf(response, "c");
            UUID d = jobIdOf(response, "d");

            Worker worker = startWorker(props(2, 30_000));
            awaitStatusPromoting(b, "DEAD");
            awaitStatusPromoting(c, "SUCCEEDED");
            awaitStatusPromoting(d, "UPSTREAM_FAILED");
            // Stopped, so the jobs below stay PENDING and the cancels cannot race a run.
            worker.stop();

            // A second workflow and a job, cancelled before they run, a schedule, and every read path.
            String second = submitWorkflowOk(token, "{\"name\": \"w2\", \"jobs\": [{\"key\": \"x\", "
                    + "\"type\": \"demo.work\", \"payload\": {\"note\": \"" + SECRET + "\"}}]}");
            cancelWorkflow(token, workflowIdOf(second)).andExpect(status().isOk());
            String job = submitOk(token, "{\"type\": \"demo.work\", \"payload\": {\"note\": \"" + SECRET + "\"}}");
            cancelJob(token, job).andExpect(status().isOk());
            mockMvc.perform(post("/api/v1/schedules")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"type\": \"demo.work\", \"cron\": \"0 0 9 * * *\", \"payload\": {\"note\": \""
                                    + SECRET + "\"}}"))
                    .andExpect(status().isCreated());
            // Refused requests must not echo the value either.
            submit(token, "{\"type\": \"no.such.type\", \"payload\": {\"note\": \"" + SECRET + "\"}}")
                    .andExpect(status().isBadRequest());

            List<String> adminBodies = List.of(
                    adminGet("/api/v1/admin/jobs?status=DEAD", admin),
                    adminGet("/api/v1/admin/jobs?status=CANCELLED", admin),
                    adminGet("/api/v1/admin/queues", admin),
                    adminGet("/api/v1/admin/workers", admin));

            await().atMost(PATIENCE).until(() -> !events.isEmpty());
            assertThat(events).as("the Pub/Sub events were captured").isNotEmpty();
            assertThat(String.join("\n", events)).doesNotContain(SECRET);
            assertThat(String.join("\n", adminBodies)).doesNotContain(SECRET);
            assertThat(output.getAll()).as("the log capture works").contains(b.toString());
            assertThat(output.getAll()).doesNotContain(SECRET);
            assertThat(rowsContaining("audit_logs")).as("audit_logs").isZero();
            assertThat(rowsContaining("job_attempts")).as("job_attempts").isZero();
        } finally {
            container.stop();
            container.destroy();
            jdbc.update("delete from recurring_schedules");
        }
    }

    private String adminGet(String path, String adminToken) throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** Rows of the table whose whole text form contains the secret. */
    private long rowsContaining(String table) {
        return jdbc.queryForObject(
                "select count(*) from " + table + " t where t::text like ?", Long.class, "%" + SECRET + "%");
    }
}
