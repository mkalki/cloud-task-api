package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.FailureResult;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.RetryPolicy;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Retry with backoff, permanent failures, the DEAD end state, and cancel versus retry. */
@WorkerTestContext
class RetryIntegrationTest extends WorkerTestSupport {

    @Autowired
    private RetryPolicy retryPolicy;

    private UUID submitFlaky(String payload, int maxAttempts) throws Exception {
        return submitJob(token, FlakyHandler.TYPE, 5, payload, 300, maxAttempts);
    }

    private List<Integer> attemptNumbersOf(UUID id) {
        return jdbc.queryForList("select attempt_no from job_attempts where job_id = ? order by id", Integer.class, id);
    }

    private boolean inAnyQueue(UUID id) {
        return inReady(id) || inProcessing(id) || inScheduled(id, 5);
    }

    @Test
    void aJobThatFailsTwiceAndThenSucceedsLeavesThreeAttemptRows() throws Exception {
        UUID id = submitFlaky("{\"failUntilAttempt\": 3}", 3);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatusPromoting(id, "SUCCEEDED");

        assertThat(outcomesOf(id)).containsExactly("FAILED", "FAILED", "SUCCEEDED");
        assertThat(attemptNumbersOf(id)).containsExactly(1, 2, 3);
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(3);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select started_at, finished_at, error from job_attempts where job_id = ? order by id", id);
        for (int i = 1; i < rows.size(); i++) {
            Timestamp previousFinished = (Timestamp) rows.get(i - 1).get("finished_at");
            Timestamp started = (Timestamp) rows.get(i).get("started_at");
            assertThat(started).as("attempt " + (i + 1) + " starts after attempt " + i + " ended")
                    .isAfterOrEqualTo(previousFinished);
        }
        assertThat((String) rows.get(0).get("error")).contains("flaky failure on attempt 1");
        assertThat((String) rows.get(1).get("error")).contains("flaky failure on attempt 2");
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(inAnyQueue(id)).isFalse());
    }

    @Test
    void everyFailureSchedulesTheNextRunInsideTheBackoffCeilingOfThatAttempt() throws Exception {
        UUID id = submitFlaky("{}", 4);

        for (int attempt = 1; attempt <= 3; attempt++) {
            ClaimedJob run = startAbandonedRun(id, 30_000);
            assertThat(run.attempt()).isEqualTo(attempt);

            assertThat(failureService.recordFailure(failedRun(run), JobAttemptOutcome.FAILED, "boom", false))
                    .isEqualTo(FailureResult.RETRY_SCHEDULED);

            assertThat(statusOf(id)).isEqualTo("PENDING");
            Timestamp failedAt = jdbc.queryForObject(
                    "select finished_at from job_attempts where job_id = ? order by id desc limit 1",
                    Timestamp.class, id);
            Timestamp runAt = jdbc.queryForObject("select run_at from jobs where id = ?", Timestamp.class, id);
            long delayMs = Duration.between(failedAt.toInstant(), runAt.toInstant()).toMillis();
            assertThat(delayMs).as("delay after failed attempt " + attempt)
                    .isBetween(0L, retryPolicy.ceiling(attempt).toMillis());
            assertThat(inScheduled(id, 5)).as("the retry is in jobs:scheduled").isTrue();
            assertThat(inProcessing(id)).isFalse();
        }
        assertThat(retryPolicy.ceiling(3)).isGreaterThan(retryPolicy.ceiling(1));
    }

    @Test
    void anAlwaysFailingJobIsDeadAfterExactlyMaxAttemptsFailedAttempts() throws Exception {
        UUID id = submitFlaky("{}", 3);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatusPromoting(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("FAILED", "FAILED", "FAILED");
        assertThat(attemptNumbersOf(id)).containsExactly(1, 2, 3);
        assertThat(jdbc.queryForObject("select last_error from jobs where id = ?", String.class, id))
                .contains("flaky failure on attempt 3");
        assertThat(jdbc.queryForObject("select finished_at from jobs where id = ?", Timestamp.class, id)).isNotNull();
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(inAnyQueue(id)).isFalse());
    }

    @Test
    void aJobWithOneAttemptIsDeadAfterItsFirstFailure() throws Exception {
        UUID id = submitFlaky("{}", 1);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("FAILED");
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(inAnyQueue(id)).isFalse());
    }

    @Test
    void aPermanentFailureIsDeadAfterOneAttemptEvenWithAttemptsLeft() throws Exception {
        UUID id = submitFlaky("{\"permanent\": true}", 5);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("FAILED");
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error from jobs where id = ?", String.class, id))
                .contains("permanent test failure");
        assertThat(inScheduled(id, 5)).isFalse();
    }

    @Test
    void aTimeoutIsRetriedAndTheAttemptKeepsTheTimeoutOutcome() throws Exception {
        UUID id = submitJob(token, "demo.work", 5, "{\"durationMs\": 20000}", 1, 2);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatusPromoting(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("TIMEOUT", "TIMEOUT");
    }

    @Test
    void aJobWithNoHandlerIsDeadAtOnce() throws Exception {
        UUID id = submitFlaky("{}", 5);
        promoteAll();
        jdbc.update("update jobs set type = 'no.such.type' where id = ?", id);
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("FAILED");
        assertThat(jdbc.queryForObject("select last_error from jobs where id = ?", String.class, id))
                .contains("No handler is registered");
    }

    // ---------- cancel and retry ----------

    @Test
    void aCancelledJobIsNeverRetriedAfterItsRunFails() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{\"fail\": true}", 300, 3);
        promoteAll();
        startWorker(props(1, 30_000));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());

        cancelJob(token, id.toString()).andExpect(status().isOk());
        controlled.open(id);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(outcomesOf(id)).containsExactly("FENCED"));
        assertThat(statusOf(id)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(redis.opsForZSet().zCard(RedisKeys.SCHEDULED)).isZero();
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(inProcessing(id)).isFalse());
    }

    @Test
    void aJobWaitingForItsRetryDelayCanBeCancelledAndNeverRunsAgain() throws Exception {
        UUID id = submitFlaky("{}", 3);
        ClaimedJob run = startAbandonedRun(id, 30_000);
        failureService.recordFailure(failedRun(run), JobAttemptOutcome.FAILED, "boom", false);
        assertThat(statusOf(id)).isEqualTo("PENDING");
        assertThat(inScheduled(id, 5)).isTrue();

        cancelJob(token, id.toString()).andExpect(status().isOk());

        assertThat(statusOf(id)).isEqualTo("CANCELLED");
        assertThat(inScheduled(id, 5)).isFalse();
        startWorker(props(1, 30_000));
        await().during(Duration.ofSeconds(2)).atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            assertThat(statusOf(id)).isEqualTo("CANCELLED");
            assertThat(outcomesOf(id)).containsExactly("FAILED");
        });
    }

    // ---------- fencing and Redis ----------

    @Test
    void aFailureReportedByARunThatLostTheJobChangesNothing() throws Exception {
        UUID id = submitFlaky("{}", 3);
        ClaimedJob run = startAbandonedRun(id, 30_000);
        jdbc.update("update jobs set locked_by = 'other-worker', attempt = 2 where id = ?", id);

        FailureResult result = failureService.recordFailure(failedRun(run), JobAttemptOutcome.FAILED, "late", false);

        assertThat(result).isEqualTo(FailureResult.FENCED);
        assertThat(statusOf(id)).as("the other run still owns the job").isEqualTo("RUNNING");
        assertThat(outcomesOf(id)).containsExactly("FENCED");
        assertThat(inScheduled(id, 5)).isFalse();
    }

    @Test
    void aVeryLongErrorIsStoredCutToFourKilobytes() throws Exception {
        UUID id = submitFlaky("{}", 3);
        ClaimedJob run = startAbandonedRun(id, 30_000);

        failureService.recordFailure(failedRun(run), JobAttemptOutcome.FAILED, "e".repeat(10_000), false);

        assertThat(jdbc.queryForObject("select length(last_error) from jobs where id = ?", Integer.class, id))
                .isEqualTo(4096);
        assertThat(jdbc.queryForObject("select length(error) from job_attempts where job_id = ?", Integer.class, id))
                .isEqualTo(4096);
    }

    @Test
    void ifRedisLosesTheRetryTheReconcilerPutsItBack() throws Exception {
        UUID id = submitFlaky("{}", 3);
        ClaimedJob run = startAbandonedRun(id, 30_000);
        failureService.recordFailure(failedRun(run), JobAttemptOutcome.FAILED, "boom", false);
        assertThat(inScheduled(id, 5)).isTrue();

        flushRedis();
        assertThat(inScheduled(id, 5)).isFalse();
        reconciler.reconcile();

        assertThat(inScheduled(id, 5)).isTrue();
        assertThat(statusOf(id)).isEqualTo("PENDING");
        startWorker(props(1, 30_000));
        awaitStatusPromoting(id, "DEAD");
        assertThat(outcomesOf(id)).containsExactly("FAILED", "FAILED", "FAILED");
    }
}
