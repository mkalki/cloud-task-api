package com.mkalki.cloudtaskapi.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/v1/admin/workers: administrators only, audited, and it shows exactly the live workers. */
@WorkerTestContext
class AdminWorkersIntegrationTest extends WorkerTestSupport {

    private static final String URL = "/api/v1/admin/workers";

    private String adminToken() throws Exception {
        String adminToken = registerAndLogin("admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(adminToken));
        return adminToken;
    }

    private long auditRows(String token) {
        return jdbc.queryForObject(
                "select count(*) from audit_logs where action = 'ADMIN_WORKERS_VIEWED' and user_id = ?",
                Long.class, userIdOf(token));
    }

    @Test
    void withoutATokenTheAnswerIs401() throws Exception {
        mockMvc.perform(get(URL)).andExpect(status().isUnauthorized());
    }

    @Test
    void anOrdinaryUserGets403AndNothingIsAudited() throws Exception {
        mockMvc.perform(get(URL).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());

        assertThat(auditRows(token)).isZero();
    }

    @Test
    void anAdministratorSeesExactlyTheLiveWorkersAndTheCallIsAudited() throws Exception {
        String admin = adminToken();
        Worker first = startWorker(props(2, 30_000));
        Worker second = startWorker(props(3, 30_000));

        await().atMost(PATIENCE).untilAsserted(() ->
                mockMvc.perform(get(URL).header("Authorization", "Bearer " + admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$", hasSize(2)))
                        .andExpect(jsonPath("$[*].id", hasItems(first.workerId(), second.workerId()))));

        mockMvc.perform(get(URL).header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$[0].startedAt").exists())
                .andExpect(jsonPath("$[0].lastHeartbeatAt").exists())
                .andExpect(jsonPath("$[0].runningJobs").value(0));
        assertThat(auditRows(admin)).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aStoppedWorkerDisappearsFromTheList() throws Exception {
        String admin = adminToken();
        Worker staying = startWorker(props(1, 30_000));
        Worker leaving = startWorker(props(1, 30_000));
        await().atMost(PATIENCE).untilAsserted(() ->
                mockMvc.perform(get(URL).header("Authorization", "Bearer " + admin))
                        .andExpect(jsonPath("$", hasSize(2))));

        leaving.stop();

        mockMvc.perform(get(URL).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(staying.workerId()));
    }

    @Test
    void withNoWorkersTheListIsEmpty() throws Exception {
        mockMvc.perform(get(URL).header("Authorization", "Bearer " + adminToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }
}
