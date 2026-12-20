package com.mkalki.cloudtaskapi.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The dead-letter admin API: list, retry, delete and queue depths. Administrators only, every call audited. */
@WorkerTestContext
class AdminJobsIntegrationTest extends WorkerTestSupport {

    private static final String JOBS = "/api/v1/admin/jobs";
    private static final String QUEUES = "/api/v1/admin/queues";

    private String admin;

    @BeforeEach
    void createAdmin() throws Exception {
        admin = registerAndLogin("dlq-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));
    }

    private String bearer(String jwt) {
        return "Bearer " + jwt;
    }

    private long auditRows(String action, String jwt) {
        return jdbc.queryForObject(
                "select count(*) from audit_logs where action = ? and user_id = ?", Long.class, action, userIdOf(jwt));
    }

    /** A job that failed on its only attempt: DEAD, one FAILED attempt row, nothing left in Redis. */
    private UUID deadJob(String owner, String payload) throws Exception {
        UUID id = submitJob(owner, FlakyHandler.TYPE, 5, payload, 300, 1);
        promoteAll();
        Worker worker = startWorker(props(1, 30_000));
        awaitStatus(id, "DEAD");
        worker.stop();
        return id;
    }

    // ---------- security ----------

    @Test
    void everyAdminJobEndpointAnswers401WithoutATokenAnd403ForAnOrdinaryUserAndAuditsNothing() throws Exception {
        UUID id = UUID.randomUUID();

        mockMvc.perform(get(JOBS)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(JOBS + "/" + id + "/retry")).andExpect(status().isUnauthorized());
        mockMvc.perform(delete(JOBS + "/" + id)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(QUEUES)).andExpect(status().isUnauthorized());

        mockMvc.perform(get(JOBS).header("Authorization", bearer(token))).andExpect(status().isForbidden());
        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(token)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete(JOBS + "/" + id).header("Authorization", bearer(token)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(QUEUES).header("Authorization", bearer(token))).andExpect(status().isForbidden());

        assertThat(jdbc.queryForObject(
                "select count(*) from audit_logs where action like 'ADMIN_%' and user_id = ?",
                Long.class, userIdOf(token))).isZero();
    }

    // ---------- list ----------

    @Test
    void theDeadListShowsJobsOfEveryOwnerWithTheirErrorAndNoPayloadAndIsAudited() throws Exception {
        String other = registerAndLogin("dlq-other");
        UUID mine = deadJob(token, "{\"secret\": \"private-value-31\"}");
        UUID theirs = deadJob(other, "{}");
        UUID alive = submitJob("demo.work", 5, "{\"durationMs\": 10}");

        String body = mockMvc.perform(get(JOBS).header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", hasItem(mine.toString())))
                .andExpect(jsonPath("$.content[*].id", hasItem(theirs.toString())))
                .andExpect(jsonPath("$.content[*].id", not(hasItem(alive.toString()))))
                .andExpect(jsonPath("$.content[?(@.id=='" + mine + "')].ownerId").value((int) userIdOf(token)))
                .andExpect(jsonPath("$.content[?(@.id=='" + mine + "')].status").value("DEAD"))
                .andExpect(jsonPath("$.content[?(@.id=='" + mine + "')].lastError").value("IllegalStateException: flaky failure on attempt 1"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("private-value-31").doesNotContain("payload");
        assertThat(auditRows("ADMIN_JOBS_VIEWED", admin)).isEqualTo(1);
    }

    @Test
    void theListIsPagedAndValidated() throws Exception {
        deadJob(token, "{}");
        deadJob(token, "{}");

        mockMvc.perform(get(JOBS + "?size=1&page=0").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(2));
        mockMvc.perform(get(JOBS + "?size=101").header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get(JOBS + "?size=0").header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get(JOBS + "?page=-1").header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get(JOBS + "?status=NOT_A_STATUS").header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void anotherStatusCanBeListedToo() throws Exception {
        UUID pending = submitJob("demo.work", 5, "{\"durationMs\": 10}");

        mockMvc.perform(get(JOBS + "?status=PENDING").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", hasItem(pending.toString())));
    }

    // ---------- retry ----------

    @Test
    void anAdminRetryBringsADeadJobBackAndItRunsWithAFreshAttemptCounter() throws Exception {
        UUID id = deadJob(token, "{}");
        assertThat(outcomesOf(id)).containsExactly("FAILED");
        // The operator fixed the cause: the same job now does something that works.
        jdbc.update("update jobs set type = 'demo.work', payload = '{\"durationMs\": 10}'::jsonb where id = ?", id);

        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attempt").value(0))
                .andExpect(jsonPath("$.finishedAt").doesNotExist());

        assertThat(inScheduled(id, 5)).isTrue();
        startWorker(props(1, 30_000));
        awaitStatusPromoting(id, "SUCCEEDED");

        assertThat(outcomesOf(id)).containsExactly("FAILED", "SUCCEEDED");
        assertThat(jdbc.queryForList("select attempt_no from job_attempts where job_id = ? order by id", Integer.class, id))
                .as("attempt_no restarts at 1, the old row stays as history").containsExactly(1, 1);
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(auditRows("ADMIN_JOB_RETRIED", admin)).isEqualTo(1);
    }

    @Test
    void theOwnerSeesTheAttemptsOfBothRunsInTheOrderTheyHappened() throws Exception {
        UUID id = deadJob(token, "{}");
        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isOk());
        jdbc.update("update jobs set type = 'demo.work', payload = '{\"durationMs\": 10}'::jsonb where id = ?", id);
        startWorker(props(1, 30_000));
        awaitStatusPromoting(id, "SUCCEEDED");

        getJob(token, id.toString())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts.length()").value(2))
                .andExpect(jsonPath("$.attempts[0].outcome").value("FAILED"))
                .andExpect(jsonPath("$.attempts[0].attemptNo").value(1))
                .andExpect(jsonPath("$.attempts[1].outcome").value("SUCCEEDED"))
                .andExpect(jsonPath("$.attempts[1].attemptNo").value(1));
    }

    @Test
    void retryingAnUnknownJobIs404AndRetryingAJobThatIsNotDeadIs409() throws Exception {
        UUID pending = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        UUID succeeded = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        jdbc.update("update jobs set status = 'SUCCEEDED', finished_at = now() where id = ?", succeeded);

        mockMvc.perform(post(JOBS + "/" + UUID.randomUUID() + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isNotFound());
        mockMvc.perform(post(JOBS + "/" + pending + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isConflict());
        mockMvc.perform(post(JOBS + "/" + succeeded + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isConflict());
        mockMvc.perform(post(JOBS + "/not-a-uuid/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isBadRequest());

        assertThat(statusOf(succeeded)).isEqualTo("SUCCEEDED");
        assertThat(auditRows("ADMIN_JOB_RETRIED", admin)).isZero();
    }

    @Test
    void twoRetriesOfTheSameJobReopenItOnce() throws Exception {
        UUID id = deadJob(token, "{}");

        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isOk());
        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isConflict());

        assertThat(auditRows("ADMIN_JOB_RETRIED", admin)).isEqualTo(1);
    }

    @Test
    void aRetriedJobThatIsCancelledNeverRuns() throws Exception {
        UUID id = deadJob(token, "{}");
        mockMvc.perform(post(JOBS + "/" + id + "/retry").header("Authorization", bearer(admin)))
                .andExpect(status().isOk());

        cancelJob(token, id.toString()).andExpect(status().isOk());

        assertThat(statusOf(id)).isEqualTo("CANCELLED");
        assertThat(inScheduled(id, 5)).isFalse();
    }

    // ---------- delete ----------

    @Test
    void deletingADeadJobRemovesItAndItsAttemptsAndIsAudited() throws Exception {
        UUID id = deadJob(token, "{}");
        assertThat(attemptRows(id)).isEqualTo(1);

        mockMvc.perform(delete(JOBS + "/" + id).header("Authorization", bearer(admin)))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("select count(*) from jobs where id = ?", Integer.class, id)).isZero();
        assertThat(attemptRows(id)).isZero();
        assertThat(auditRows("ADMIN_JOB_DELETED", admin)).isEqualTo(1);
        getJob(token, id.toString()).andExpect(status().isNotFound());
        mockMvc.perform(delete(JOBS + "/" + id).header("Authorization", bearer(admin)))
                .andExpect(status().isNotFound());
    }

    @Test
    void aJobThatIsNotDeadCannotBeDeleted() throws Exception {
        UUID pending = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        UUID running = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        jdbc.update("update jobs set status = 'RUNNING', attempt = 1, locked_by = 'w', lease_expires_at = now() where id = ?", running);

        mockMvc.perform(delete(JOBS + "/" + pending).header("Authorization", bearer(admin)))
                .andExpect(status().isConflict());
        mockMvc.perform(delete(JOBS + "/" + running).header("Authorization", bearer(admin)))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("select count(*) from jobs where id in (?, ?)", Integer.class, pending, running))
                .isEqualTo(2);
        assertThat(auditRows("ADMIN_JOB_DELETED", admin)).isZero();
    }

    // ---------- queues ----------

    @Test
    void theQueueDepthsShowScheduledReadyAndProcessingAndAreAudited() throws Exception {
        mockMvc.perform(get(QUEUES).header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheduled").value(0))
                .andExpect(jsonPath("$.ready").value(0))
                .andExpect(jsonPath("$.processing").value(0));

        UUID first = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        UUID second = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        UUID third = submitJob(token, "demo.work", 5, "{\"durationMs\": 10}", 300);
        mockMvc.perform(get(QUEUES).header("Authorization", bearer(admin)))
                .andExpect(jsonPath("$.scheduled").value(3));

        promoteAll();
        assertThat(queue.claim(clock.millis() + 30_000)).isPresent();
        mockMvc.perform(get(QUEUES).header("Authorization", bearer(admin)))
                .andExpect(jsonPath("$.scheduled").value(0))
                .andExpect(jsonPath("$.ready").value(2))
                .andExpect(jsonPath("$.processing").value(1));

        assertThat(auditRows("ADMIN_QUEUES_VIEWED", admin)).isEqualTo(3);
        assertThat(first).isNotEqualTo(second).isNotEqualTo(third);
    }
}
