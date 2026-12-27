package com.mkalki.cloudtaskapi.worker;

import com.jayway.jsonpath.JsonPath;
import com.mkalki.cloudtaskapi.job.FailureResult;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The workflow REST API: submit and its validation, read, cancel, ownership and audit. */
@WorkerTestContext
class WorkflowApiIntegrationTest extends WorkflowTestSupport {

    private static final String QUICK = "{\"durationMs\": 0}";

    private String quickDiamond() {
        return diamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
    }

    private long workflowsOf(String userToken) {
        return jdbc.queryForObject("select count(*) from workflows where owner_id = ?", Long.class, userIdOf(userToken));
    }

    // ---------- submit ----------

    @Test
    void aSubmittedWorkflowAnswers201WithEveryJobAndEdgeAndIsAudited() throws Exception {
        String response = submitWorkflow(token, quickDiamond())
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", startsWith("/api/v1/workflows/")))
                .andExpect(jsonPath("$.name").value("diamond"))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.jobs.length()").value(4))
                .andExpect(jsonPath("$.jobs[0].key").value("a"))
                .andExpect(jsonPath("$.jobs[0].status").value("PENDING"))
                .andExpect(jsonPath("$.jobs[0].pendingParents").value(0))
                .andExpect(jsonPath("$.jobs[3].key").value("d"))
                .andExpect(jsonPath("$.jobs[3].status").value("BLOCKED"))
                .andExpect(jsonPath("$.jobs[3].pendingParents").value(2))
                .andExpect(jsonPath("$.dependencies.length()").value(4))
                .andExpect(jsonPath("$.dependencies[0].from").value("a"))
                .andExpect(jsonPath("$.dependencies[0].to").value("b"))
                .andReturn().getResponse().getContentAsString();

        String id = workflowIdOf(response);
        getWorkflow(token, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.jobs.length()").value(4));
        // Workflow jobs are ordinary jobs of their owner.
        getJob(token, jobIdOf(response, "d").toString())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workflowId").value(id));
        assertThat(auditRows("WORKFLOW_SUBMITTED", token)).isEqualTo(1);
    }

    @Test
    void aCycleIsRejectedWith422NamingTheKeysAndNothingIsStored() throws Exception {
        String body = """
                {"name": "loop",
                 "jobs": [{"key": "start", "type": "demo.work"}, {"key": "x", "type": "demo.work"},
                          {"key": "y", "type": "demo.work"}],
                 "dependencies": [{"from": "start", "to": "x"}, {"from": "x", "to": "y"}, {"from": "y", "to": "x"}]}
                """;

        String message = submitWorkflow(token, body)
                .andExpect(status().isUnprocessableEntity())
                .andReturn().getResponse().getContentAsString();

        assertThat(message).startsWith("Workflow has a cycle: ").contains("x -> y").contains("y -> x");
        assertThat(message).doesNotContain("start");
        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void anUnknownKeyASelfDependencyAndADuplicateKeyAreRejectedWith400() throws Exception {
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work"}],
                 "dependencies": [{"from": "a", "to": "ghost"}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Dependency refers to an unknown job key: ghost"));
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work"}],
                 "dependencies": [{"from": "a", "to": "a"}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Job a cannot depend on itself"));
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work"}, {"key": "a", "type": "demo.work"}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Duplicate job key: a"));

        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void aBadJobInsideTheWorkflowIsRejectedWithItsKeyAndNothingIsStored() throws Exception {
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "ok", "type": "demo.work"}, {"key": "bad", "type": "no.such.type"}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(startsWith("Job bad: Unknown job type.")));
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "bad", "type": "demo.work", "payload": {"durationMs": -1}}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(startsWith("Job bad: ")));
        submitWorkflow(token, """
                {"jobs": [{"key": "a", "type": "demo.work"}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.name").value("Workflow name is required"));
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work", "priority": 10}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$['jobs[0].priority']").value("Priority must be between 0 and 9"));

        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void aBodyAboveOneMegabyteIsRefusedWith413() throws Exception {
        String big = "x".repeat(1_100_000);
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work", "payload": {"note": "%s"}}]}
                """.formatted(big))
                .andExpect(status().isPayloadTooLarge());
        assertThat(workflowsOf(token)).isZero();
    }

    // ---------- limits inside the API ----------

    @Test
    void moreThan100JobsOrMoreThan500DependenciesAreRejected() throws Exception {
        String jobs = IntStream.rangeClosed(0, 100)
                .mapToObj(i -> "{\"key\": \"j" + i + "\", \"type\": \"demo.work\"}")
                .collect(Collectors.joining(","));
        submitWorkflow(token, "{\"name\": \"w\", \"jobs\": [" + jobs + "]}")
                .andExpect(status().isBadRequest())
                .andExpect(content().string("A workflow can have at most 100 jobs"));

        String edges = IntStream.rangeClosed(0, 500)
                .mapToObj(i -> "{\"from\": \"a\", \"to\": \"b\"}")
                .collect(Collectors.joining(","));
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work"}, {"key": "b", "type": "demo.work"}],
                 "dependencies": [%s]}
                """.formatted(edges))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("A workflow can have at most 500 dependencies"));

        assertThat(workflowsOf(token)).isZero();
    }

    @Test
    void theSixtyFourKilobytePayloadCapStillAppliesToEachJobOfAWorkflow() throws Exception {
        String big = "x".repeat(70_000);
        submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "small", "type": "demo.work"},
                                       {"key": "huge", "type": "demo.work", "payload": {"note": "%s"}}]}
                """.formatted(big))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().string("Job huge: Payload exceeds 65536 bytes"));

        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    // ---------- per-handler validation for every job ----------

    @Test
    void everyJobIsCheckedByItsHandlerNotOnlyTheFirst() throws Exception {
        submitWorkflow(token, """
                {"name": "w", "jobs": [
                   {"key": "first", "type": "demo.work", "payload": {"durationMs": 10}},
                   {"key": "second", "type": "tasks.daily-digest"},
                   {"key": "third", "type": "demo.work", "payload": {"durationMs": 999999999}}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(startsWith("Job third: demo.work durationMs")));
        submitWorkflow(token, """
                {"name": "w", "jobs": [
                   {"key": "first", "type": "demo.work"},
                   {"key": "digest", "type": "tasks.daily-digest", "payload": {"user": 1}}]}
                """)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(startsWith("Job digest: tasks.daily-digest takes no payload fields")));

        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void aGlobalCleanupInsideAWorkflowNeedsTheAdminRole() throws Exception {
        submitWorkflow(token, """
                {"name": "w", "jobs": [
                   {"key": "first", "type": "demo.work"},
                   {"key": "wipe", "type": "maintenance.cleanup", "payload": {"scope": "GLOBAL"}}]}
                """)
                .andExpect(status().isForbidden());

        assertThat(workflowsOf(token)).isZero();
        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void errorsDoNotRepeatPayloadValues() throws Exception {
        String message = submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "demo.work", "payload": {"durationMs": "SECRET-4711"}}]}
                """)
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(message).startsWith("Job a: ").doesNotContain("SECRET-4711");

        message = submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "hook", "type": "http.webhook",
                   "payload": {"url": "https://admin:SECRET-4711@example.com/x"}}]}
                """)
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(message).startsWith("Job hook: ").doesNotContain("SECRET-4711").doesNotContain("example.com");

        message = submitWorkflow(token, """
                {"name": "w", "jobs": [{"key": "a", "type": "SECRET-4711"}]}
                """)
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(message).doesNotContain("SECRET-4711");
    }

    @Test
    void withoutATokenTheWorkflowEndpointsAnswer401() throws Exception {
        mockMvc.perform(post(WORKFLOWS).contentType(MediaType.APPLICATION_JSON).content(quickDiamond()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(WORKFLOWS + "/" + UUID.randomUUID())).andExpect(status().isUnauthorized());
        mockMvc.perform(post(WORKFLOWS + "/" + UUID.randomUUID() + "/cancel")).andExpect(status().isUnauthorized());
    }

    // ---------- ownership ----------

    @Test
    void anotherUserCanNeitherReadNorCancelTheWorkflowNorSeeItsJobs() throws Exception {
        String response = submitWorkflowOk(token, quickDiamond());
        String id = workflowIdOf(response);
        String other = registerAndLogin("intruder");

        getWorkflow(other, id).andExpect(status().isNotFound());
        cancelWorkflow(other, id).andExpect(status().isNotFound());
        getWorkflow(other, UUID.randomUUID().toString()).andExpect(status().isNotFound());
        for (String key : List.of("a", "b", "c", "d")) {
            getJob(other, jobIdOf(response, key).toString()).andExpect(status().isNotFound());
            // 404 before the "part of a workflow" 409: the intruder learns nothing about the job.
            cancelJob(other, jobIdOf(response, key).toString()).andExpect(status().isNotFound());
        }
        mockMvc.perform(get("/api/v1/jobs").header("Authorization", "Bearer " + other))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));

        assertThat(statusOf(jobIdOf(response, "a"))).isEqualTo("PENDING");
        assertThat(statusOf(jobIdOf(response, "d"))).isEqualTo("BLOCKED");
        assertThat(auditRows("WORKFLOW_CANCELLED", other)).isZero();
    }

    // ---------- cancel ----------

    @Test
    void cancelStopsTheRunningJobCancelsTheRestAndEmptiesRedis() throws Exception {
        String response = submitWorkflowOk(token, diamond(
                job("a", ControlledHandler.TYPE, "{}", 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1)));
        String id = workflowIdOf(response);
        UUID a = jobIdOf(response, "a");
        // A short lease: the worker renews every second and notices the cancel at the next renewal.
        startWorker(props(1, 3_000));
        await().atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            assertThat(controlled.hasStarted(a)).isTrue();
        });

        cancelWorkflow(token, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.jobs[*].status").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.is("CANCELLED"))));

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.wasInterrupted(a)).isTrue());
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(inProcessing(a)).isFalse());
        assertThat(redis.opsForZSet().zCard(RedisKeys.SCHEDULED)).isZero();
        assertThat(redis.opsForZSet().zCard(RedisKeys.READY)).isZero();
        for (String key : List.of("a", "b", "c", "d")) {
            assertThat(statusOf(jobIdOf(response, key))).isEqualTo("CANCELLED");
        }
        assertThat(auditRows("WORKFLOW_CANCELLED", token)).isEqualTo(1);

        // Again: a no-op.
        cancelWorkflow(token, id).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(auditRows("WORKFLOW_CANCELLED", token)).isEqualTo(1);
    }

    @Test
    void aLateSuccessAfterCancelIsFencedAndReleasesNoChild() throws Exception {
        String response = submitWorkflowOk(token, quickDiamond());
        UUID a = jobIdOf(response, "a");
        UUID b = jobIdOf(response, "b");
        ClaimedJob runA = startAbandonedRun(a, 30_000);

        cancelWorkflow(token, workflowIdOf(response)).andExpect(status().isOk());
        boolean accepted = runService.succeed(runA);

        assertThat(accepted).isFalse();
        assertThat(statusOf(a)).isEqualTo("CANCELLED");
        assertThat(outcomesOf(a)).containsExactly("FENCED");
        assertThat(statusOf(b)).isEqualTo("CANCELLED");
        assertThat(pendingParentsOf(b)).as("no decrement for a fenced result").isEqualTo(1);
        assertThat(inScheduled(b, 5)).isFalse();
    }

    @Test
    void aLateFailureAfterCancelIsFencedAndFailsNoDescendant() throws Exception {
        String response = submitWorkflowOk(token, quickDiamond());
        UUID a = jobIdOf(response, "a");
        ClaimedJob runA = startAbandonedRun(a, 30_000);

        cancelWorkflow(token, workflowIdOf(response)).andExpect(status().isOk());
        FailureResult result = failureService.recordFailure(failedRun(runA), JobAttemptOutcome.FAILED, "late", true);

        assertThat(result).isEqualTo(FailureResult.FENCED);
        for (String key : List.of("a", "b", "c", "d")) {
            assertThat(statusOf(jobIdOf(response, key))).as(key).isEqualTo("CANCELLED");
        }
    }

    @Test
    void cancelRemovesAQueuedJobFromRedisSoNoWorkerRunsIt() throws Exception {
        String response = submitWorkflowOk(token, quickDiamond());
        UUID a = jobIdOf(response, "a");
        promoteAll();
        assertThat(statusOf(a)).isEqualTo("QUEUED");
        assertThat(inReady(a)).isTrue();

        cancelWorkflow(token, workflowIdOf(response)).andExpect(status().isOk());

        assertThat(inReady(a)).isFalse();
        startWorker(props(1, 30_000));
        await().during(Duration.ofSeconds(1)).atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            assertThat(statusOf(a)).isEqualTo("CANCELLED");
            assertThat(attemptRows(a)).isZero();
        });
    }

    @Test
    void aSingleWorkflowJobCannotBeCancelledOnItsOwn() throws Exception {
        String response = submitWorkflowOk(token, quickDiamond());

        String message = cancelJob(token, jobIdOf(response, "b").toString())
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();

        assertThat(message).contains("Cancel the workflow instead");
        assertThat(statusOf(jobIdOf(response, "b"))).isEqualTo("BLOCKED");
    }

    @Test
    void aWorkflowThatAlreadySucceededCannotBeCancelled() throws Exception {
        String response = submitWorkflowOk(token, """
                {"name": "single", "jobs": [{"key": "only", "type": "demo.work", "payload": {"durationMs": 0}}]}
                """);
        String id = workflowIdOf(response);
        startWorker(props(1, 30_000));
        awaitStatusPromoting(jobIdOf(response, "only"), "SUCCEEDED");

        cancelWorkflow(token, id)
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("already SUCCEEDED")));
        assertThat(JsonPath.<String>read(
                getWorkflow(token, id).andReturn().getResponse().getContentAsString(), "$.status"))
                .isEqualTo("SUCCEEDED");
    }
}
