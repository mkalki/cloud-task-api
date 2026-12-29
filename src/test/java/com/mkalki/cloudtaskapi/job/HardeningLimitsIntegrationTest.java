package com.mkalki.cloudtaskapi.job;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F10: every limit of the PRD (FR-10.1) is hit once over HTTP, at the value just past the edge, and the value on the
 * edge is accepted. Nothing may be stored for a refused request. The active-job cap has its own, deeper class
 * (JobActiveLimitIntegrationTest); here it is only checked for jobs, workflows and the per-user scope.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "cloudtask.jobs.max-active-per-user=5")
class HardeningLimitsIntegrationTest extends JobApiTestSupport {

    private static String job(String extraFields) {
        return "{\"type\": \"demo.work\", \"payload\": {\"durationMs\": 10}" + extraFields + "}";
    }

    private ResultActions postJson(String path, String token, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String workflowOf(int jobs, List<String> edges) {
        String jobList = IntStream.range(0, jobs)
                .mapToObj(i -> "{\"key\": \"k" + i + "\", \"type\": \"demo.work\"}")
                .collect(Collectors.joining(","));
        return "{\"name\": \"big\", \"jobs\": [" + jobList + "], \"dependencies\": [" + String.join(",", edges) + "]}";
    }

    // ---------- payload size ----------

    @Test
    void aPayloadOverSixtyFourKilobytesIsRefusedWith413AndAPayloadUnderItIsAccepted() throws Exception {
        String token = registerAndLogin("limit-payload");

        // About 66,010 bytes of payload: over the 65,536 payload limit, under the 72 KB body limit, so the validator
        // (not the body filter) is what refuses it.
        submit(token, "{\"type\": \"demo.work\", \"payload\": {\"pad\": \"" + "x".repeat(66_000) + "\"}}")
                .andExpect(status().isPayloadTooLarge());
        assertThat(jobCountFor(token)).isZero();

        submit(token, "{\"type\": \"demo.work\", \"payload\": {\"pad\": \"" + "x".repeat(60_000) + "\"}}")
                .andExpect(status().isCreated());
    }

    @Test
    void aRequestBodyOverTheTransportLimitIsRefusedBeforeItIsParsedOnJobsAndSchedulesAndWorkflows() throws Exception {
        String token = registerAndLogin("limit-body");
        String huge = "{\"type\": \"demo.work\", \"payload\": {\"pad\": \"" + "x".repeat(80_000) + "\"}}";

        postJson("/api/v1/jobs", token, huge).andExpect(status().isPayloadTooLarge());
        postJson("/api/v1/schedules", token,
                "{\"type\": \"demo.work\", \"cron\": \"0 0 9 * * *\", \"payload\": {\"pad\": \""
                        + "x".repeat(80_000) + "\"}}")
                .andExpect(status().isPayloadTooLarge());
        postJson("/api/v1/workflows", token, "{\"name\": \"" + "x".repeat(1_100_000) + "\"}")
                .andExpect(status().isPayloadTooLarge());

        assertThat(jobCountFor(token)).isZero();
    }

    // ---------- attempts, timeout, priority ----------

    @Test
    void maxAttemptsIsCappedAtTen() throws Exception {
        String token = registerAndLogin("limit-attempts");

        submit(token, job(", \"maxAttempts\": 11")).andExpect(status().isBadRequest());
        submit(token, job(", \"maxAttempts\": 0")).andExpect(status().isBadRequest());
        assertThat(jobCountFor(token)).isZero();

        submit(token, job(", \"maxAttempts\": 10")).andExpect(status().isCreated());
    }

    @Test
    void timeoutSecondsIsCappedAtOneHour() throws Exception {
        String token = registerAndLogin("limit-timeout");

        submit(token, job(", \"timeoutSeconds\": 3601")).andExpect(status().isBadRequest());
        submit(token, job(", \"timeoutSeconds\": 0")).andExpect(status().isBadRequest());
        assertThat(jobCountFor(token)).isZero();

        submit(token, job(", \"timeoutSeconds\": 3600")).andExpect(status().isCreated());
    }

    @Test
    void theSameCapsApplyToEveryJobInsideAWorkflow() throws Exception {
        String token = registerAndLogin("limit-wf-caps");

        postJson("/api/v1/workflows", token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work", "maxAttempts": 11}]}
                """).andExpect(status().isBadRequest());
        postJson("/api/v1/workflows", token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work", "timeoutSeconds": 3601}]}
                """).andExpect(status().isBadRequest());

        assertThat(jobCountFor(token)).isZero();
    }

    // ---------- workflow size ----------

    @Test
    void aWorkflowOfOneHundredAndOneJobsIsRefusedAndOneOfExactlyOneHundredPassesTheSizeCheck() throws Exception {
        String token = registerAndLogin("limit-wf-jobs");

        postJson("/api/v1/workflows", token, workflowOf(101, List.of()))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("at most 100 jobs")));
        assertThat(jobCountFor(token)).isZero();

        // 100 jobs are over the per-user cap of 5 in this class, so this one is refused for the cap, not for its size.
        postJson("/api/v1/workflows", token, workflowOf(100, List.of()))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void moreThanFiveHundredDependenciesAreRefused() throws Exception {
        String token = registerAndLogin("limit-wf-edges");
        List<String> edges = new ArrayList<>();
        for (int from = 0; from < 100 && edges.size() < 501; from++) {
            for (int to = from + 1; to < 100 && edges.size() < 501; to++) {
                edges.add("{\"from\": \"k" + from + "\", \"to\": \"k" + to + "\"}");
            }
        }
        assertThat(edges).hasSize(501);

        postJson("/api/v1/workflows", token, workflowOf(100, edges))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("at most 500 dependencies")));
        assertThat(jobCountFor(token)).isZero();
    }

    // ---------- active-job cap ----------

    @Test
    void theActiveJobCapStopsTheSixthJobAndAWorkflowThatWouldCrossItAndIsPerUser() throws Exception {
        String token = registerAndLogin("limit-active");
        String other = registerAndLogin("limit-active-other");

        for (int i = 0; i < 5; i++) {
            submit(token, job("")).andExpect(status().isCreated());
        }
        submit(token, job("")).andExpect(status().isTooManyRequests());
        postJson("/api/v1/workflows", token, workflowOf(1, List.of())).andExpect(status().isTooManyRequests());
        assertThat(jobCountFor(token)).isEqualTo(5);

        submit(other, job("")).andExpect(status().isCreated());
    }
}
