package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.FailureResult;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.scheduler.QueueReconciler.ReconcileResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Lock order: every path that changes a workflow's jobs takes the workflow row lock BEFORE any job row.
 *
 * <p>Each test holds the workflow lock in another transaction, starts one path, waits until it blocks on that lock,
 * and then proves the blocked transaction holds no job row: a third transaction can lock those rows at once (with a
 * lock timeout, so a held row fails the test instead of hanging it). If a path locked a job row first, a cancel
 * holding the workflow lock and waiting for that row would deadlock with it.
 */
@WorkerTestContext
class WorkflowLockingIntegrationTest extends WorkflowTestSupport {

    private static final String QUICK = "{\"durationMs\": 0}";

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ExecutorService pool = Executors.newCachedThreadPool();

    private String workflowId;
    private UUID a;
    private UUID b;
    private UUID c;
    private UUID d;

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    /** a -> (b, c) -> d of quick jobs with one attempt each. b has the highest priority, so it is claimed first. */
    private void submitDiamond() throws Exception {
        String response = submitWorkflowOk(token, diamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 9, 1),
                job("c", "demo.work", QUICK, 1, 1),
                job("d", "demo.work", QUICK, 5, 1)));
        workflowId = workflowIdOf(response);
        a = jobIdOf(response, "a");
        b = jobIdOf(response, "b");
        c = jobIdOf(response, "c");
        d = jobIdOf(response, "d");
    }

    /** Another transaction takes the workflow row lock and keeps it until {@code release} is counted down. */
    private void holdWorkflowLock(CountDownLatch release) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.queryForList("select id from workflows where id = ? for update", UUID.fromString(workflowId));
            locked.countDown();
            try {
                release.await(60, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, SECONDS)).isTrue();
    }

    private long sessionsWaitingOnALock() {
        return jdbc.queryForObject(
                "select count(*) from pg_stat_activity where wait_event_type = 'Lock' and pid <> pg_backend_pid()",
                Long.class);
    }

    /** Starts {@code action} and returns once it is blocked on a lock (the workflow lock held by this test). */
    private <T> Future<T> startAndWaitUntilBlocked(Callable<T> action) {
        long before = sessionsWaitingOnALock();
        Future<T> future = pool.submit(action);
        await().atMost(PATIENCE).until(() -> sessionsWaitingOnALock() > before);
        assertThat(future.isDone()).as("the action waits for the workflow lock").isFalse();
        return future;
    }

    /** Fails if any other transaction holds a lock on the job row (it would wait more than 2 s). */
    private void assertJobRowsAreFree(UUID... ids) {
        for (UUID id : ids) {
            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                jdbc.execute("set local lock_timeout = '2s'");
                jdbc.queryForList("select id from jobs where id = ? for update", id);
            });
        }
    }

    // ---------- each path waits for the workflow lock before touching a job row ----------

    @Test
    void aCompletionTakesTheWorkflowLockBeforeItsOwnRow() throws Exception {
        submitDiamond();
        ClaimedJob runA = startAbandonedRun(a, 30_000);
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<Boolean> completion = startAndWaitUntilBlocked(() -> runService.succeed(runA));
        assertJobRowsAreFree(a, b, c, d);
        release.countDown();

        assertThat(completion.get(30, SECONDS)).isTrue();
        assertThat(statusOf(b)).isEqualTo("PENDING");
        assertThat(statusOf(c)).isEqualTo("PENDING");
    }

    @Test
    void aDeathTakesTheWorkflowLockBeforeItsOwnRowAndItsDescendants() throws Exception {
        submitDiamond();
        ClaimedJob runA = startAbandonedRun(a, 30_000);
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<FailureResult> failure = startAndWaitUntilBlocked(() ->
                failureService.recordFailure(failedRun(runA), JobAttemptOutcome.FAILED, "boom", true));
        assertJobRowsAreFree(a, b, c, d);
        release.countDown();

        assertThat(failure.get(30, SECONDS)).isEqualTo(FailureResult.DEAD);
        for (UUID id : new UUID[]{b, c, d}) {
            assertThat(statusOf(id)).isEqualTo("UPSTREAM_FAILED");
        }
    }

    @Test
    void theReaperTakesTheWorkflowLockBeforeItRecoversADeadJob() throws Exception {
        submitDiamond();
        startAbandonedRun(a, 200);
        awaitLeaseExpired(a);
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<?> reap = startAndWaitUntilBlocked(() -> {
            reaper.reap();
            return null;
        });
        assertJobRowsAreFree(a, b, c, d);
        release.countDown();

        reap.get(30, SECONDS);
        assertThat(statusOf(a)).isEqualTo("DEAD");
        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
    }

    @Test
    void aCancelTakesTheWorkflowLockBeforeAnyJobRow() throws Exception {
        submitDiamond();
        startAbandonedRun(a, 30_000);
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<Integer> cancel = startAndWaitUntilBlocked(() ->
                cancelWorkflow(token, workflowId).andReturn().getResponse().getStatus());
        assertJobRowsAreFree(a, b, c, d);
        release.countDown();

        assertThat(cancel.get(30, SECONDS)).isEqualTo(200);
        for (UUID id : new UUID[]{a, b, c, d}) {
            assertThat(statusOf(id)).isEqualTo("CANCELLED");
        }
    }

    @Test
    void anAdminRetryTakesTheWorkflowLockBeforeAnyJobRow() throws Exception {
        String admin = registerAndLogin("lock-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));
        submitDiamond();
        assertThat(runService.succeed(startAbandonedRun(a, 30_000))).isTrue();
        ClaimedJob runB = startAbandonedRun(b, 30_000);
        assertThat(failureService.recordFailure(failedRun(runB), JobAttemptOutcome.FAILED, "boom", true))
                .isEqualTo(FailureResult.DEAD);
        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<Integer> retry = startAndWaitUntilBlocked(() -> mockMvc
                .perform(post("/api/v1/admin/jobs/" + b + "/retry").header("Authorization", "Bearer " + admin))
                .andReturn().getResponse().getStatus());
        assertJobRowsAreFree(a, b, c, d);
        release.countDown();

        assertThat(retry.get(30, SECONDS)).isEqualTo(200);
        assertThat(statusOf(b)).isEqualTo("PENDING");
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).as("neither b (retried) nor c has succeeded").isEqualTo(2);
    }

    @Test
    void theReconcilerTakesTheWorkflowLockBeforeItReleasesABlockedJob() throws Exception {
        submitDiamond();
        jdbc.update("update jobs set pending_parents = 0 where id = ?", d);
        CountDownLatch release = new CountDownLatch(1);
        holdWorkflowLock(release);

        Future<ReconcileResult> reconcile = startAndWaitUntilBlocked(() -> reconciler.reconcile());
        assertJobRowsAreFree(d);
        release.countDown();

        assertThat(reconcile.get(30, SECONDS).blockedReleased()).isEqualTo(1);
        assertThat(statusOf(d)).isEqualTo("PENDING");
    }

    // ---------- a completion and a cancel at the same moment ----------

    /**
     * The scenario the lock order exists for. Both wait on the workflow lock; whichever gets it first wins and the
     * other sees its result. No deadlock either way, and the end state is consistent: every job finished, the
     * workflow CANCELLED, and nothing runnable left in Redis.
     */
    @Test
    void aCompletionAndACancelAtTheSameMomentNeverDeadlock() throws Exception {
        for (int round = 0; round < 3; round++) {
            submitDiamond();
            ClaimedJob runA = startAbandonedRun(a, 30_000);
            CountDownLatch release = new CountDownLatch(1);
            holdWorkflowLock(release);

            Future<Boolean> completion = startAndWaitUntilBlocked(() -> runService.succeed(runA));
            Future<Integer> cancel = startAndWaitUntilBlocked(() ->
                    cancelWorkflow(token, workflowId).andReturn().getResponse().getStatus());
            release.countDown();

            boolean completed = completion.get(30, SECONDS);
            assertThat(cancel.get(30, SECONDS)).isEqualTo(200);

            if (completed) {
                assertThat(statusOf(a)).isEqualTo("SUCCEEDED");
            } else {
                assertThat(statusOf(a)).isEqualTo("CANCELLED");
                assertThat(outcomesOf(a)).containsExactly("FENCED");
            }
            for (UUID id : new UUID[]{b, c, d}) {
                assertThat(statusOf(id)).isEqualTo("CANCELLED");
            }
            assertThat(workflowStatus(token, workflowId)).isEqualTo("CANCELLED");

            // A child enqueued after the cancel removed it from Redis is dropped by the promoter.
            promoteAll();
            assertThat(redis.opsForZSet().zCard(RedisKeys.READY)).isZero();
            assertThat(redis.opsForZSet().zCard(RedisKeys.SCHEDULED)).isZero();
            assertThat(List.of(statusOf(b), statusOf(c))).containsOnly("CANCELLED");
        }
    }
}
