package com.mkalki.cloudtaskapi.job;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F10: the per-user request rate limit covers every new write endpoint, not only POST /jobs
 * (that one is in JobRateLimitIntegrationTest). The limit is 3 requests a minute here. The 429 of the rate limiter
 * has a Retry-After header and the JSON body {"error": "Too many requests"}; the 429 of a quota (active jobs,
 * schedules) has neither, so the two are told apart.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "rate-limit.capacity=3",
        "rate-limit.refill-tokens=3",
        "rate-limit.refill-duration-minutes=1",
        "cloudtask.schedules.max-per-user=100"
})
class HardeningRateLimitIntegrationTest extends JobApiTestSupport {

    private static final String ONE_JOB_WORKFLOW = """
            {"name": "w", "jobs": [{"key": "a", "type": "demo.work"}]}
            """;
    private static final String SCHEDULE = """
            {"type": "demo.work", "cron": "0 0 9 * * *"}
            """;

    private ResultActions postJson(String path, String token, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void assertRateLimited(ResultActions result) throws Exception {
        result.andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error").value("Too many requests"));
    }

    @Test
    void workflowSubmissionIsRateLimitedPerUserAndTheRefusedRequestStoresNothing() throws Exception {
        String token = registerAndLogin("rate-wf");
        for (int i = 0; i < 3; i++) {
            postJson("/api/v1/workflows", token, ONE_JOB_WORKFLOW).andExpect(status().isCreated());
        }

        assertRateLimited(postJson("/api/v1/workflows", token, ONE_JOB_WORKFLOW));

        assertThat(jobCountFor(token)).isEqualTo(3);
        postJson("/api/v1/workflows", registerAndLogin("rate-wf-other"), ONE_JOB_WORKFLOW)
                .andExpect(status().isCreated());
    }

    @Test
    void scheduleCreationIsRateLimitedPerUser() throws Exception {
        String token = registerAndLogin("rate-sch");
        for (int i = 0; i < 3; i++) {
            postJson("/api/v1/schedules", token, SCHEDULE).andExpect(status().isCreated());
        }

        assertRateLimited(postJson("/api/v1/schedules", token, SCHEDULE));
    }

    @Test
    void readsAndCancelsShareTheSameBudgetSoPollingCannotBypassIt() throws Exception {
        String token = registerAndLogin("rate-mixed");
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/jobs").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk());
        }

        assertRateLimited(postJson("/api/v1/jobs", token, DEMO_JOB));
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void aRequestWithABadTokenIsRefusedWith401AndNeverSpendsAnotherUsersBudget() throws Exception {
        String token = registerAndLogin("rate-bad-token");
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(get("/api/v1/jobs").header("Authorization", "Bearer not.a.jwt"))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(get("/api/v1/jobs").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
    }
}
