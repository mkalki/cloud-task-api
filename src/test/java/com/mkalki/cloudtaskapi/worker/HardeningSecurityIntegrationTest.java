package com.mkalki.cloudtaskapi.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F10 security review of the job, workflow, schedule and admin endpoints, over MockMvc with the real filter chain.
 * Real-HTTP status codes of the admin endpoints are in AdminWorkersHttpIntegrationTest; the WebSocket is in
 * RealtimeIntegrationTest and WebSocketHardeningIntegrationTest.
 *
 * <p>Three questions, asked of every endpoint: does it need a token, does it keep one user out of another user's
 * data (404, never 403, so that a stranger cannot tell "not yours" from "does not exist"), and does it refuse to
 * accept a target the server must not call.
 */
@WorkerTestContext
class HardeningSecurityIntegrationTest extends WorkflowTestSupport {

    private static final String SECRET = "secret-person-4f7c@example.com";
    private static final UUID SOME_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private String admin;

    @BeforeEach
    void createAdmin() throws Exception {
        jdbc.update("delete from recurring_schedules");
        admin = registerAndLogin("hard-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));
    }

    private ResultActions call(HttpMethod method, String path, String userToken, String body) throws Exception {
        var builder = request(method, path);
        if (userToken != null) {
            builder.header("Authorization", "Bearer " + userToken);
        }
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(builder);
    }

    private static final List<String[]> USER_ENDPOINTS = List.of(
            new String[]{"POST", "/api/v1/jobs"},
            new String[]{"GET", "/api/v1/jobs"},
            new String[]{"GET", "/api/v1/jobs/" + SOME_ID},
            new String[]{"POST", "/api/v1/jobs/" + SOME_ID + "/cancel"},
            new String[]{"POST", "/api/v1/workflows"},
            new String[]{"GET", "/api/v1/workflows/" + SOME_ID},
            new String[]{"POST", "/api/v1/workflows/" + SOME_ID + "/cancel"},
            new String[]{"POST", "/api/v1/schedules"},
            new String[]{"GET", "/api/v1/schedules"},
            new String[]{"DELETE", "/api/v1/schedules/" + SOME_ID});

    private static final List<String[]> ADMIN_ENDPOINTS = List.of(
            new String[]{"GET", "/api/v1/admin/jobs"},
            new String[]{"POST", "/api/v1/admin/jobs/" + SOME_ID + "/retry"},
            new String[]{"DELETE", "/api/v1/admin/jobs/" + SOME_ID},
            new String[]{"GET", "/api/v1/admin/queues"},
            new String[]{"GET", "/api/v1/admin/workers"});

    // ---------- authentication and RBAC ----------

    @Test
    void everyUserEndpointAnswers401WithoutATokenAndWithABrokenOne() throws Exception {
        for (String[] endpoint : USER_ENDPOINTS) {
            call(HttpMethod.valueOf(endpoint[0]), endpoint[1], null, "{}")
                    .andExpect(status().isUnauthorized());
            call(HttpMethod.valueOf(endpoint[0]), endpoint[1], "not.a.jwt", "{}")
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void everyAdminEndpointAnswers401WithoutATokenAnd403ForAnOrdinaryUser() throws Exception {
        for (String[] endpoint : ADMIN_ENDPOINTS) {
            call(HttpMethod.valueOf(endpoint[0]), endpoint[1], null, null)
                    .andExpect(status().isUnauthorized());
            call(HttpMethod.valueOf(endpoint[0]), endpoint[1], token, null)
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void aDeniedAdminCallChangesNothing() throws Exception {
        UUID dead = submitJob("demo.work", 5, "{\"failProbability\": 1}");
        jdbc.update("update jobs set status = 'DEAD' where id = ?", dead);

        call(HttpMethod.POST, "/api/v1/admin/jobs/" + dead + "/retry", token, null).andExpect(status().isForbidden());
        call(HttpMethod.DELETE, "/api/v1/admin/jobs/" + dead, token, null).andExpect(status().isForbidden());

        assertThat(statusOf(dead)).isEqualTo("DEAD");
    }

    @Test
    void anAdminSeesTheAdminListsButTheyCarryNoPayload() throws Exception {
        UUID dead = submitJob("demo.work", 5, "{\"note\": \"" + SECRET + "\"}");
        jdbc.update("update jobs set status = 'DEAD' where id = ?", dead);

        for (String path : List.of("/api/v1/admin/jobs", "/api/v1/admin/queues", "/api/v1/admin/workers")) {
            String body = call(HttpMethod.GET, path, admin, null)
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).as(path).doesNotContain(SECRET);
        }
    }

    @Test
    void anAdminTokenOfADemotedUserStopsWorkingAtOnce() throws Exception {
        call(HttpMethod.GET, "/api/v1/admin/queues", admin, null).andExpect(status().isOk());

        jdbc.update("update users set role = 'USER' where id = ?", userIdOf(admin));

        call(HttpMethod.GET, "/api/v1/admin/queues", admin, null).andExpect(status().isForbidden());
    }

    // ---------- ownership ----------

    @Test
    void aStrangerCannotReadOrCancelAJobAndGetsTheSameAnswerAsForAMissingJob() throws Exception {
        String owner = registerAndLogin("hard-owner");
        String stranger = registerAndLogin("hard-stranger");
        String id = submitOk(owner, "{\"type\": \"demo.work\", \"payload\": {\"note\": \"" + SECRET + "\"}}");

        String forStranger = getJob(stranger, id).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        String forMissing = getJob(stranger, SOME_ID.toString()).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        cancelJob(stranger, id).andExpect(status().isNotFound());

        assertThat(forStranger).doesNotContain(SECRET);
        assertThat(forStranger.replace(id, "ID")).isEqualTo(forMissing.replace(SOME_ID.toString(), "ID"));
        assertThat(statusOf(UUID.fromString(id))).isNotEqualTo("CANCELLED");
        mockMvc.perform(get("/api/v1/jobs").header("Authorization", "Bearer " + stranger))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));
    }

    @Test
    void aStrangerCannotReadOrCancelAWorkflowOrSeeItsJobs() throws Exception {
        String owner = registerAndLogin("hard-wf-owner");
        String stranger = registerAndLogin("hard-wf-stranger");
        String response = submitWorkflowOk(owner, diamond(
                job("a", "demo.work", "{}", 5, 1), job("b", "demo.work", "{}", 5, 1),
                job("c", "demo.work", "{}", 5, 1), job("d", "demo.work", "{}", 5, 1)));
        String workflowId = workflowIdOf(response);
        String jobId = jobIdOf(response, "a").toString();

        getWorkflow(stranger, workflowId).andExpect(status().isNotFound());
        cancelWorkflow(stranger, workflowId).andExpect(status().isNotFound());
        getJob(stranger, jobId).andExpect(status().isNotFound());
        cancelJob(stranger, jobId).andExpect(status().isNotFound());

        assertThat(workflowStatus(owner, workflowId)).isEqualTo("RUNNING");
    }

    @Test
    void aStrangerCannotSeeOrDeleteASchedule() throws Exception {
        String owner = registerAndLogin("hard-sch-owner");
        String stranger = registerAndLogin("hard-sch-stranger");
        String body = call(HttpMethod.POST, "/api/v1/schedules", owner,
                "{\"type\": \"demo.work\", \"cron\": \"0 0 9 * * *\"}")
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = com.jayway.jsonpath.JsonPath.read(body, "$.id");

        call(HttpMethod.GET, "/api/v1/schedules", stranger, null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        call(HttpMethod.DELETE, "/api/v1/schedules/" + id, stranger, null).andExpect(status().isNotFound());
        call(HttpMethod.GET, "/api/v1/schedules", owner, null).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void aPathIdThatIsNotAUuidIsRefusedAsAClientError() throws Exception {
        for (String path : List.of("/api/v1/jobs/1", "/api/v1/workflows/x", "/api/v1/jobs/1%27%20or%20%271%27=%271")) {
            int code = call(HttpMethod.GET, path, token, null).andReturn().getResponse().getStatus();
            assertThat(code).as(path).isBetween(400, 499);
        }
    }

    // ---------- SSRF at every entry that accepts a job ----------

    private static final List<String> FORBIDDEN_TARGETS = List.of(
            "http://127.0.0.1:8080/x",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/x",
            "http://[::ffff:169.254.169.254]/x",
            "http://10.0.0.5/x",
            "http://192.168.1.1/x",
            "http://user:pass@hooks.example.com/x",
            "file:///etc/passwd",
            "gopher://127.0.0.1:70/_x");

    @Test
    void aWebhookToAPrivateOrMetadataAddressIsRefusedAtSubmitByJobsWorkflowsAndSchedules() throws Exception {
        for (String url : FORBIDDEN_TARGETS) {
            String payload = "{\"url\": \"" + url + "\"}";
            submit(token, "{\"type\": \"http.webhook\", \"payload\": " + payload + "}")
                    .andExpect(status().isBadRequest());
            submitWorkflow(token, "{\"name\": \"w\", \"jobs\": [{\"key\": \"a\", \"type\": \"http.webhook\", "
                    + "\"payload\": " + payload + "}]}")
                    .andExpect(status().isBadRequest());
            call(HttpMethod.POST, "/api/v1/schedules", token,
                    "{\"type\": \"http.webhook\", \"cron\": \"0 0 9 * * *\", \"payload\": " + payload + "}")
                    .andExpect(status().isBadRequest());
        }

        assertThat(jobCountFor(token)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from workflows where owner_id = ?", Long.class,
                userIdOf(token))).isZero();
        assertThat(jdbc.queryForObject("select count(*) from recurring_schedules where owner_id = ?", Long.class,
                userIdOf(token))).isZero();
    }

    // Host names are judged at connect time, where the DNS answer is checked: ValidatingDnsResolverTest and
    // WebhookClientTest cover that, and WebhookJobIntegrationTest covers the worker path.
}
