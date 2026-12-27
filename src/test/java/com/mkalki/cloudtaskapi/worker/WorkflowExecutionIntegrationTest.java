package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.JobStateMachine;
import com.mkalki.cloudtaskapi.scheduler.QueueReconciler.ReconcileResult;
import com.mkalki.cloudtaskapi.workflow.ReadyJob;
import com.mkalki.cloudtaskapi.workflow.WorkflowProgress;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Workflows end to end on real PostgreSQL and Redis with real workers: dependency order, parallel branches,
 * failure propagation, admin retry, duplicate completions and a lost enqueue.
 */
@WorkerTestContext
class WorkflowExecutionIntegrationTest extends WorkflowTestSupport {

    private static final String CONTROLLED = ControlledHandler.TYPE;
    private static final String QUICK = "{\"durationMs\": 0}";

    @Autowired
    private JobStateMachine stateMachine;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private WorkflowProgress workflowProgress;

    private UUID a;
    private UUID b;
    private UUID c;
    private UUID d;
    private String workflowId;

    private void submitDiamond(String jobA, String jobB, String jobC, String jobD) throws Exception {
        String response = submitWorkflowOk(token, diamond(jobA, jobB, jobC, jobD));
        workflowId = workflowIdOf(response);
        a = jobIdOf(response, "a");
        b = jobIdOf(response, "b");
        c = jobIdOf(response, "c");
        d = jobIdOf(response, "d");
    }

    /** Promotes and reconciles while it waits, like the scheduler's timers do. */
    private void awaitStarted(UUID id) {
        await().atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            reconciler.reconcile();
            assertThat(controlled.hasStarted(id)).as("job %s started", id).isTrue();
        });
    }

    // ---------- order and parallelism ----------

    @Test
    void aDiamondRunsInDependencyOrderAndBothMiddleJobsRunAtTheSameTimeOnTwoWorkers() throws Exception {
        submitDiamond(
                job("a", CONTROLLED, "{}", 5, 1),
                job("b", CONTROLLED, "{}", 5, 1),
                job("c", CONTROLLED, "{}", 5, 1),
                job("d", CONTROLLED, "{}", 5, 1));

        assertThat(statusOf(a)).isEqualTo("PENDING");
        assertThat(inScheduled(a, 5)).as("the root is enqueued after the commit").isTrue();
        for (UUID child : new UUID[]{b, c, d}) {
            assertThat(statusOf(child)).isEqualTo("BLOCKED");
            assertThat(inScheduled(child, 5)).isFalse();
        }
        assertThat(pendingParentsOf(b)).isEqualTo(1);
        assertThat(pendingParentsOf(c)).isEqualTo(1);
        assertThat(pendingParentsOf(d)).isEqualTo(2);

        // One job at a time per worker: b and c can only overlap if both workers take one.
        startWorker(props(1, 30_000));
        startWorker(props(1, 30_000));

        awaitStarted(a);
        assertThat(statusOf(b)).isEqualTo("BLOCKED");
        controlled.open(a);
        awaitStatus(a, "SUCCEEDED");

        awaitStarted(b);
        awaitStarted(c);
        assertThat(statusOf(b)).isEqualTo("RUNNING");
        assertThat(statusOf(c)).isEqualTo("RUNNING");
        assertThat(lockedByOf(b)).as("b and c run on different workers").isNotEqualTo(lockedByOf(c));
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).isEqualTo(2);

        controlled.open(b);
        awaitStatus(b, "SUCCEEDED");
        assertThat(statusOf(d)).as("d still waits for c").isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).isEqualTo(1);
        assertThat(controlled.hasStarted(d)).isFalse();
        assertThat(workflowStatus(token, workflowId)).isEqualTo("RUNNING");

        controlled.open(c);
        awaitStarted(d);
        assertThat(timeOf("started_at", d)).isAfterOrEqualTo(timeOf("finished_at", b));
        assertThat(timeOf("started_at", d)).isAfterOrEqualTo(timeOf("finished_at", c));
        controlled.open(d);
        awaitStatus(d, "SUCCEEDED");

        assertThat(workflowStatus(token, workflowId)).isEqualTo("SUCCEEDED");
        for (UUID id : new UUID[]{a, b, c, d}) {
            assertThat(outcomesOf(id)).containsExactly("SUCCEEDED");
        }
    }

    // ---------- failure propagation and admin retry ----------

    @Test
    void aDeadMiddleJobFailsItsDescendantButTheOtherBranchStillRuns() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", FlakyHandler.TYPE, "{\"permanent\": true}", 5, 3),
                job("c", CONTROLLED, "{}", 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        startWorker(props(2, 30_000));

        awaitStatusPromoting(b, "DEAD");

        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
        assertThat(timeOf("finished_at", d)).isNotNull();
        assertThat(outcomesOf(d)).as("d never ran").isEmpty();
        awaitStarted(c);
        assertThat(statusOf(c)).as("the other branch is not affected").isEqualTo("RUNNING");
        assertThat(workflowStatus(token, workflowId)).as("c is still running").isEqualTo("RUNNING");

        controlled.open(c);
        awaitStatus(c, "SUCCEEDED");
        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
        assertThat(workflowStatus(token, workflowId)).isEqualTo("FAILED");
    }

    @Test
    void anAdminRetryOfTheDeadJobReopensItsDescendantAndTheWorkflowFinishes() throws Exception {
        String admin = registerAndLogin("wf-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", FlakyHandler.TYPE, "{\"permanent\": true}", 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        Worker worker = startWorker(props(2, 30_000));
        awaitStatusPromoting(b, "DEAD");
        awaitStatusPromoting(c, "SUCCEEDED");
        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
        // Stopped, so the counter can be checked before anything runs again.
        worker.stop();

        // A workflow job cannot be deleted on its own: d would lose a parent.
        mockMvc.perform(delete("/api/v1/admin/jobs/" + b).header("Authorization", "Bearer " + admin))
                .andExpect(status().isConflict());

        // The cause is fixed (the job now does harmless work), then an admin retries it.
        jdbc.update("update jobs set type = 'demo.work', payload = '{\"durationMs\": 0}'::jsonb where id = ?", b);
        mockMvc.perform(post("/api/v1/admin/jobs/" + b + "/retry").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));

        // Recomputed from the real parents: c already succeeded and is not counted again, b is counted.
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).isEqualTo(1);
        assertThat(timeOf("finished_at", d)).isNull();

        startWorker(props(2, 30_000));
        awaitStatusPromoting(d, "SUCCEEDED");
        assertThat(pendingParentsOf(d)).isZero();
        assertThat(workflowStatus(token, workflowId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aJobWithTwoDeadParentsReopensOnlyWhenBothHaveBeenRetried() throws Exception {
        String admin = registerAndLogin("wf-admin");
        jdbc.update("update users set role = 'ADMIN' where id = ?", userIdOf(admin));
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", FlakyHandler.TYPE, "{\"permanent\": true}", 5, 1),
                job("c", FlakyHandler.TYPE, "{\"permanent\": true}", 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        Worker worker = startWorker(props(2, 30_000));
        awaitStatusPromoting(b, "DEAD");
        awaitStatusPromoting(c, "DEAD");
        assertThat(statusOf(d)).isEqualTo("UPSTREAM_FAILED");
        worker.stop();

        jdbc.update("update jobs set type = 'demo.work', payload = '{\"durationMs\": 0}'::jsonb where id in (?, ?)", b, c);
        mockMvc.perform(post("/api/v1/admin/jobs/" + b + "/retry").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk());
        assertThat(statusOf(d)).as("c is still DEAD, so d cannot run yet").isEqualTo("UPSTREAM_FAILED");

        mockMvc.perform(post("/api/v1/admin/jobs/" + c + "/retry").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk());
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).as("neither b nor c has succeeded yet").isEqualTo(2);
        assertThat(timeOf("finished_at", d)).isNull();

        startWorker(props(2, 30_000));
        awaitStatusPromoting(d, "SUCCEEDED");
        assertThat(workflowStatus(token, workflowId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aRootLostWithItsWorkerAndOutOfAttemptsFailsTheWholeGraph() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        startAbandonedRun(a, 200);
        awaitLeaseExpired(a);

        awaitReaped(a, "DEAD");

        assertThat(outcomesOf(a)).containsExactly("WORKER_LOST");
        for (UUID id : new UUID[]{b, c, d}) {
            assertThat(statusOf(id)).isEqualTo("UPSTREAM_FAILED");
        }
        assertThat(workflowStatus(token, workflowId)).isEqualTo("FAILED");
    }

    // ---------- exactly one decrement per parent ----------

    @Test
    void aDuplicateCompletionOfAParentDoesNotDecrementItsChildTwice() throws Exception {
        // b has the highest priority, so the claims below take a, then b (c waits in ready).
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 9, 1),
                job("c", "demo.work", QUICK, 1, 1),
                job("d", "demo.work", QUICK, 5, 1));

        ClaimedJob runA = startAbandonedRun(a, 30_000);
        assertThat(runService.succeed(runA)).isTrue();
        assertThat(statusOf(b)).isEqualTo("PENDING");
        assertThat(statusOf(c)).isEqualTo("PENDING");
        assertThat(inScheduled(b, 9)).isTrue();

        ClaimedJob runB = startAbandonedRun(b, 30_000);
        assertThat(runService.succeed(runB)).isTrue();
        assertThat(pendingParentsOf(d)).isEqualTo(1);

        // The same completion arrives again (a retried report, a duplicate message): it is fenced.
        assertThat(runService.succeed(runB)).isFalse();
        assertThat(runService.succeed(runA)).isFalse();

        assertThat(pendingParentsOf(d)).isEqualTo(1);
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(outcomesOf(b)).containsExactly("SUCCEEDED", "FENCED");
    }

    @Test
    void theCounterNeverGoesBelowZero() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        jdbc.update("update jobs set pending_parents = 0 where id = ?", d);

        // A decrement on a child that waits for nobody changes nothing (pending_parents > 0 in the WHERE)...
        int changed = new TransactionTemplate(transactionManager)
                .execute(tx -> stateMachine.parentSucceeded(List.of(d), clock.instant()));
        assertThat(changed).isZero();
        assertThat(pendingParentsOf(d)).isZero();

        // ...and the database refuses a negative value outright (chk_jobs_pending_parents, V9).
        assertThatThrownBy(() -> jdbc.update("update jobs set pending_parents = -1 where id = ?", d))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aSuccessfulRetryOfAParentDecrementsOnceAndTheFailedAttemptDidNotDecrementAtAll() throws Exception {
        // b fails once and succeeds on its second attempt: only the success may count for d.
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", FlakyHandler.TYPE, "{\"failUntilAttempt\": 2}", 5, 3),
                job("c", CONTROLLED, "{}", 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        startWorker(props(2, 30_000));

        awaitStatusPromoting(b, "SUCCEEDED");
        assertThat(outcomesOf(b)).containsExactly("FAILED", "SUCCEEDED");
        assertThat(statusOf(d)).isEqualTo("BLOCKED");
        assertThat(pendingParentsOf(d)).as("only b's success counted; c still runs").isEqualTo(1);

        awaitStarted(c);
        controlled.open(c);
        awaitStatusPromoting(d, "SUCCEEDED");
        assertThat(pendingParentsOf(d)).isZero();
    }

    @Test
    void aDeathFailsEveryTransitiveDescendantAndLeavesAnIndependentBranchRunning() throws Exception {
        // a -> b -> c -> d is one chain; e is an independent root; f depends on e only.
        String response = submitWorkflowOk(token, """
                {"name": "chain",
                 "jobs": [%s, %s, %s, %s, %s, %s],
                 "dependencies": [{"from": "a", "to": "b"}, {"from": "b", "to": "c"}, {"from": "c", "to": "d"},
                                  {"from": "e", "to": "f"}]}
                """.formatted(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", FlakyHandler.TYPE, "{\"permanent\": true}", 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1),
                job("e", CONTROLLED, "{}", 5, 1),
                job("f", "demo.work", QUICK, 5, 1)));
        startWorker(props(2, 30_000));

        awaitStatusPromoting(jobIdOf(response, "b"), "DEAD");

        assertThat(statusOf(jobIdOf(response, "c"))).isEqualTo("UPSTREAM_FAILED");
        assertThat(statusOf(jobIdOf(response, "d"))).as("two levels below the dead job").isEqualTo("UPSTREAM_FAILED");
        assertThat(statusOf(jobIdOf(response, "a"))).isEqualTo("SUCCEEDED");
        assertThat(statusOf(jobIdOf(response, "f"))).isEqualTo("BLOCKED");

        UUID e = jobIdOf(response, "e");
        awaitStarted(e);
        controlled.open(e);
        awaitStatusPromoting(jobIdOf(response, "f"), "SUCCEEDED");
        assertThat(workflowStatus(token, workflowIdOf(response))).isEqualTo("FAILED");
    }

    // ---------- transaction boundary between the job and workflow packages ----------

    @Test
    void graphChangesRefuseToRunOutsideTheCallersTransactionAndEnqueueRefusesToRunInsideOne() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        UUID workflow = UUID.fromString(workflowId);

        // Without a surrounding transaction each call would commit on its own, splitting the status change from
        // the change to its children. MANDATORY makes that a loud error instead.
        assertThatThrownBy(() -> workflowProgress.lock(workflow))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> workflowProgress.parentSucceeded(a, clock.instant()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> workflowProgress.parentDied(a, clock.instant()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> workflowProgress.reopenDescendants(workflow, a, clock.instant()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> workflowProgress.releaseIfNoParentsLeft(d, clock.instant()))
                .isInstanceOf(IllegalTransactionStateException.class);

        // Redis before the commit could hold a job whose row then rolls back.
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                workflowProgress.enqueue(List.of(new ReadyJob(b, 5, clock.instant())))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(inScheduled(b, 5)).isFalse();
        assertThat(pendingParentsOf(b)).isEqualTo(1);
    }

    // ---------- crash between the commit and the enqueue ----------

    @Test
    void ifTheChildrenNeverReachRedisTheReconcilerPutsThemThereAndTheWorkflowFinishes() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        ClaimedJob runA = startAbandonedRun(a, 30_000);
        assertThat(runService.succeed(runA)).isTrue();

        // The process "died" after the commit: the children are PENDING in PostgreSQL but not in Redis.
        flushRedis();
        assertThat(statusOf(b)).isEqualTo("PENDING");
        assertThat(inScheduled(b, 5)).isFalse();
        assertThat(inScheduled(c, 5)).isFalse();

        reconciler.reconcile();

        assertThat(inScheduled(b, 5)).isTrue();
        assertThat(inScheduled(c, 5)).isTrue();
        startWorker(props(2, 30_000));
        awaitStatusPromoting(d, "SUCCEEDED");
        assertThat(workflowStatus(token, workflowId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aBlockedJobWithNoParentLeftIsReleasedByTheReconciler() throws Exception {
        submitDiamond(
                job("a", "demo.work", QUICK, 5, 1),
                job("b", "demo.work", QUICK, 5, 1),
                job("c", "demo.work", QUICK, 5, 1),
                job("d", "demo.work", QUICK, 5, 1));
        // A state the normal path never leaves behind (the counter reaches 0 and the job becomes PENDING in one
        // transaction), made by hand.
        jdbc.update("update jobs set pending_parents = 0 where id = ?", d);

        ReconcileResult result = reconciler.reconcile();

        assertThat(result.blockedReleased()).isEqualTo(1);
        assertThat(statusOf(d)).isEqualTo("PENDING");
        assertThat(inScheduled(d, 5)).isTrue();
        assertThat(statusOf(b)).isEqualTo("BLOCKED");
    }
}
