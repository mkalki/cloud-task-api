package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.FailureResult;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.scheduler.JobReaper;
import com.mkalki.cloudtaskapi.scheduler.QueueReconciler;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The reaper: lost workers, several reapers at once, live leases, stale Redis entries and a Redis wipe. */
@WorkerTestContext
class ReaperIntegrationTest extends WorkerTestSupport {

    private UUID submitDemo(int maxAttempts) throws Exception {
        return submitJob(token, "demo.work", 5, "{\"durationMs\": 10}", 300, maxAttempts);
    }

    /** Runs the promoter and the reaper over and over, as the scheduler timers would, until the job has the status. */
    private void awaitRecovered(UUID id, String expected) {
        await().atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            reaper.reap();
            assertThat(statusOf(id)).isEqualTo(expected);
        });
    }

    private void expireInRedis(UUID id) {
        redis.opsForZSet().add(RedisKeys.PROCESSING, id.toString(), clock.millis() - 1000);
    }

    // ---------- a worker that vanished ----------

    @Test
    void aLostRunIsRecordedAsWorkerLostThenRetriedAndSucceeds() throws Exception {
        UUID id = submitDemo(3);
        startAbandonedRun(id, 300);
        assertThat(statusOf(id)).isEqualTo("RUNNING");
        Timestamp startedAt = jdbc.queryForObject("select started_at from jobs where id = ?", Timestamp.class, id);
        awaitLeaseExpired(id);

        JobReaper.ReapResult result = reaper.reap();

        assertThat(result.lostJobsRecovered()).isEqualTo(1);
        assertThat(statusOf(id)).isEqualTo("PENDING");
        Map<String, Object> attempt = jdbc.queryForMap(
                "select attempt_no, worker_id, outcome, error, started_at, finished_at, duration_ms from job_attempts where job_id = ?", id);
        assertThat(attempt.get("outcome")).isEqualTo("WORKER_LOST");
        assertThat(attempt.get("attempt_no")).isEqualTo(1);
        assertThat(attempt.get("worker_id")).isEqualTo("dead-worker");
        assertThat(attempt.get("started_at")).as("started_at comes from the job row").isEqualTo(startedAt);
        assertThat(attempt.get("finished_at")).isNotNull();
        assertThat((Long) attempt.get("duration_ms")).isGreaterThanOrEqualTo(300L);
        assertThat((String) attempt.get("error")).contains("Worker lost").contains("dead-worker");
        assertThat(jdbc.queryForObject("select lease_expires_at from jobs where id = ?", Timestamp.class, id)).isNull();
        assertThat(inProcessing(id)).isFalse();
        assertThat(inScheduled(id, 5)).isTrue();

        startWorker(props(1, 30_000));
        awaitStatusPromoting(id, "SUCCEEDED");
        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST", "SUCCEEDED");
        assertThat(jdbc.queryForList("select attempt_no from job_attempts where job_id = ? order by id", Integer.class, id))
                .containsExactly(1, 2);
    }

    @Test
    void aLostRunOnTheLastAttemptMakesTheJobDead() throws Exception {
        UUID id = submitDemo(1);
        startAbandonedRun(id, 300);
        awaitLeaseExpired(id);

        reaper.reap();

        assertThat(statusOf(id)).isEqualTo("DEAD");
        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST");
        assertThat(jdbc.queryForObject("select finished_at from jobs where id = ?", Timestamp.class, id)).isNotNull();
        assertThat(jdbc.queryForObject("select last_error from jobs where id = ?", String.class, id))
                .contains("Worker lost");
        assertThat(inProcessing(id)).isFalse();
        assertThat(inScheduled(id, 5)).isFalse();
    }

    @Test
    void twoReapersOnTheSameExpiredJobWriteOneWorkerLostRowAndScheduleOneRetry() throws Exception {
        UUID id = submitDemo(3);
        startAbandonedRun(id, 300);
        awaitLeaseExpired(id);

        int reapers = 4;
        CyclicBarrier barrier = new CyclicBarrier(reapers);
        ExecutorService pool = Executors.newFixedThreadPool(reapers);
        try {
            List<Future<JobReaper.ReapResult>> futures = new ArrayList<>();
            for (int i = 0; i < reapers; i++) {
                Callable<JobReaper.ReapResult> task = () -> {
                    barrier.await();
                    return reaper.reap();
                };
                futures.add(pool.submit(task));
            }
            int recovered = 0;
            for (Future<JobReaper.ReapResult> future : futures) {
                recovered += future.get().lostJobsRecovered();
            }
            assertThat(recovered).as("exactly one reaper won the conditional update").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST");
        assertThat(statusOf(id)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(redis.opsForZSet().zCard(RedisKeys.SCHEDULED)).as("one retry").isEqualTo(1);
        assertThat(inProcessing(id)).isFalse();
    }

    @Test
    void aJobLeftRunningByAWorkerThatStoppedAfterItsGraceIsRecoveredOnceItsLeaseExpires() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300, 3);
        promoteAll();
        Worker stopped = startWorker(props(1, 600, Duration.ofMillis(200)));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());

        stopped.stop();

        assertThat(statusOf(id)).as("the stopped worker reported nothing").isEqualTo("RUNNING");
        assertThat(outcomesOf(id)).isEmpty();
        // The next run is a real one: swap the handler so it can finish.
        jdbc.update("update jobs set type = 'demo.work', payload = '{\"durationMs\": 10}'::jsonb where id = ?", id);
        Worker survivor = startWorker(props(1, 30_000));

        awaitRecovered(id, "SUCCEEDED");

        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST", "SUCCEEDED");
        assertThat(jdbc.queryForObject("select locked_by from jobs where id = ?", String.class, id))
                .isEqualTo(survivor.workerId());
        assertThat(jdbc.queryForObject("select worker_id from job_attempts where job_id = ? and outcome = 'WORKER_LOST'",
                String.class, id)).isEqualTo(stopped.workerId());
    }

    @Test
    void aLateResultFromTheDeadWorkerIsFencedWhetherOrNotAnotherWorkerTookOver() throws Exception {
        UUID id = submitDemo(3);
        ClaimedJob dead = startAbandonedRun(id, 300);
        awaitLeaseExpired(id);
        reaper.reap();
        assertThat(statusOf(id)).isEqualTo("PENDING");

        assertThat(runService.succeed(dead)).as("the job is PENDING again").isFalse();
        assertThat(statusOf(id)).isEqualTo("PENDING");

        awaitQueued(id);
        assertThat(queue.claim(clock.millis() + 30_000)).contains(id);
        ClaimedJob second = runService.claim(id, "worker-2", 30_000).orElseThrow();
        assertThat(second.attempt()).isEqualTo(2);

        assertThat(runService.succeed(dead)).as("attempt 2 belongs to worker-2").isFalse();
        assertThat(failureService.recordFailure(failedRun(dead), JobAttemptOutcome.FAILED, "late", false))
                .isEqualTo(FailureResult.FENCED);
        assertThat(statusOf(id)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("select locked_by from jobs where id = ?", String.class, id))
                .isEqualTo("worker-2");
        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST", "FENCED", "FENCED", "FENCED");
    }

    // ---------- leases that are still valid ----------

    @Test
    void aRunningJobWhoseDatabaseLeaseIsStillValidIsLeftAloneAndOnlyTheStaleEntryIsRemoved() throws Exception {
        UUID id = submitDemo(3);
        startAbandonedRun(id, 30_000);
        expireInRedis(id);

        JobReaper.ReapResult result = reaper.reap();

        assertThat(result.lostJobsRecovered()).isZero();
        assertThat(result.staleEntriesRemoved()).isEqualTo(1);
        assertThat(statusOf(id)).isEqualTo("RUNNING");
        assertThat(outcomesOf(id)).isEmpty();
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(inProcessing(id)).isFalse();
    }

    @Test
    void aHealthyWorkerKeepsItsJobWhileTheReaperRunsAgainAndAgain() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300, 3);
        promoteAll();
        startWorker(props(1, 600));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());

        // The lease is 600 ms and is renewed every 200 ms, so across 2.5 s it expires several times over if not renewed.
        await().during(Duration.ofMillis(2500)).atMost(PATIENCE).untilAsserted(() -> {
            reaper.reap();
            assertThat(statusOf(id)).isEqualTo("RUNNING");
            assertThat(outcomesOf(id)).isEmpty();
            assertThat(controlled.wasInterrupted(id)).isFalse();
        });

        controlled.open(id);
        awaitStatus(id, "SUCCEEDED");
        assertThat(outcomesOf(id)).containsExactly("SUCCEEDED");
    }

    @Test
    void anEntryThatAWorkerRenewedAfterTheReaperReadItIsNotRemoved() throws Exception {
        UUID id = UUID.randomUUID();
        long now = clock.millis();
        redis.opsForZSet().add(RedisKeys.PROCESSING, id.toString(), now + 30_000);

        assertThat(queue.releaseIfExpired(id, now)).isFalse();
        assertThat(inProcessing(id)).isTrue();

        redis.opsForZSet().add(RedisKeys.PROCESSING, id.toString(), now - 1);
        assertThat(queue.releaseIfExpired(id, now)).isTrue();
        assertThat(inProcessing(id)).isFalse();
        assertThat(queue.releaseIfExpired(id, now)).as("a missing entry is not an error").isFalse();
    }

    // ---------- Redis entries and Redis loss ----------

    @Test
    void aQueuedJobWhoseClaimantDiedBeforeStartingItGoesBackToReady() throws Exception {
        UUID id = submitDemo(3);
        promoteAll();
        // The worker claimed the id in Redis and died before its database update.
        assertThat(queue.claim(clock.millis() - 1000)).contains(id);
        assertThat(statusOf(id)).isEqualTo("QUEUED");
        assertThat(inProcessing(id)).isTrue();
        assertThat(inReady(id)).isFalse();

        JobReaper.ReapResult result = reaper.reap();

        assertThat(result.queuedPutBack()).isEqualTo(1);
        assertThat(inReady(id)).isTrue();
        assertThat(inProcessing(id)).isFalse();
        assertThat(statusOf(id)).isEqualTo("QUEUED");
        startWorker(props(1, 30_000));
        awaitStatus(id, "SUCCEEDED");
        assertThat(outcomesOf(id)).containsExactly("SUCCEEDED");
    }

    @Test
    void junkEntriesInProcessingAreRemoved() throws Exception {
        UUID ghost = UUID.randomUUID();
        UUID finished = submitDemo(3);
        jdbc.update("update jobs set status = 'SUCCEEDED', finished_at = now() where id = ?", finished);
        UUID pending = submitDemo(3);
        for (UUID id : List.of(ghost, finished, pending)) {
            expireInRedis(id);
        }
        redis.opsForZSet().add(RedisKeys.PROCESSING, "not-a-uuid", clock.millis() - 1000);

        JobReaper.ReapResult result = reaper.reap();

        assertThat(result.staleEntriesRemoved()).isEqualTo(3);
        assertThat(redis.opsForZSet().zCard(RedisKeys.PROCESSING)).isZero();
        assertThat(statusOf(pending)).isEqualTo("PENDING");
    }

    @Test
    void afterARedisWipeTheReaperStillRecoversAnExpiredRunFromPostgres() throws Exception {
        UUID id = submitDemo(3);
        startAbandonedRun(id, 300);
        flushRedis();
        awaitLeaseExpired(id);

        reaper.reap();

        assertThat(statusOf(id)).isEqualTo("PENDING");
        assertThat(outcomesOf(id)).containsExactly("WORKER_LOST");
        assertThat(inScheduled(id, 5)).isTrue();
    }

    @Test
    void theReconcilerRestoresTheProcessingEntryOfARunningJobAfterARedisWipe() throws Exception {
        UUID id = submitDemo(3);
        startAbandonedRun(id, 30_000);
        long leaseMs = jdbc.queryForObject("select lease_expires_at from jobs where id = ?", Timestamp.class, id)
                .toInstant().toEpochMilli();
        flushRedis();
        assertThat(inProcessing(id)).isFalse();

        QueueReconciler.ReconcileResult first = reconciler.reconcile();

        assertThat(first.runningRestored()).isEqualTo(1);
        assertThat(redis.opsForZSet().score(RedisKeys.PROCESSING, id.toString())).isEqualTo((double) leaseMs);
        assertThat(reconciler.reconcile().runningRestored()).as("a second run adds nothing").isZero();
        assertThat(statusOf(id)).isEqualTo("RUNNING");
    }

    @Test
    void aLiveWorkerKeepsRunningThroughARedisWipeOnceTheReconcilerHasRestoredItsEntry() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300, 3);
        promoteAll();
        startWorker(props(1, 3_000));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());

        flushRedis();
        reconciler.reconcile();

        await().during(Duration.ofMillis(2500)).atMost(PATIENCE).untilAsserted(() -> {
            assertThat(controlled.wasInterrupted(id)).isFalse();
            assertThat(statusOf(id)).isEqualTo("RUNNING");
        });
        controlled.open(id);
        awaitStatus(id, "SUCCEEDED");
        assertThat(outcomesOf(id)).containsExactly("SUCCEEDED");
    }

    @Test
    void aWipeThenReconcileThenReapLosesNoJob() throws Exception {
        UUID dead = submitDemo(3);
        startAbandonedRun(dead, 300);
        UUID waiting = submitDemo(3);
        UUID later = submitJob(token, "demo.work", 5, "{\"durationMs\": 10}", 300, 3);
        jdbc.update("update jobs set run_at = now() + interval '1 hour' where id = ?", later);
        flushRedis();
        awaitLeaseExpired(dead);

        reconciler.reconcile();
        reaper.reap();
        startWorker(props(1, 30_000));

        awaitStatusPromoting(waiting, "SUCCEEDED");
        awaitRecovered(dead, "SUCCEEDED");
        assertThat(outcomesOf(dead)).containsExactly("WORKER_LOST", "SUCCEEDED");
        assertThat(statusOf(later)).isEqualTo("PENDING");
        assertThat(inScheduled(later, 5)).isTrue();
    }
}
