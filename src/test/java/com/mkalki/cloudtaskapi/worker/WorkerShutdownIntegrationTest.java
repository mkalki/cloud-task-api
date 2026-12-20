package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Graceful shutdown: wait for running jobs inside the grace period, then leave the rest RUNNING. */
@WorkerTestContext
class WorkerShutdownIntegrationTest extends WorkerTestSupport {

    @Test
    void aJobThatFinishesInsideTheGraceWindowIsReportedAndNothingNewIsClaimed() throws Exception {
        UUID running = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300);
        promoteAll();
        Worker worker = startWorker(props(2, 30_000, Duration.ofSeconds(20)));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(running)).isTrue());

        Thread stopper = new Thread(worker::stop, "test-stopper");
        stopper.start();
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(worker.isRunning()).isFalse());

        // A free slot exists (concurrency 2), so only the stop can keep this job from being claimed.
        UUID late = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300);
        promoteAll();
        await().during(Duration.ofSeconds(1)).atMost(PATIENCE).untilAsserted(() -> {
            assertThat(controlled.hasStarted(late)).isFalse();
            assertThat(inReady(late)).isTrue();
        });
        assertThat(stopper.isAlive()).as("stop() is still waiting for the running job").isTrue();

        controlled.open(running);
        stopper.join(PATIENCE.toMillis());

        assertThat(stopper.isAlive()).isFalse();
        assertThat(statusOf(running)).isEqualTo("SUCCEEDED");
        assertThat(outcomesOf(running)).containsExactly("SUCCEEDED");
        assertThat(inProcessing(running)).isFalse();
        assertThat(statusOf(late)).isEqualTo("QUEUED");
        assertThat(redis.hasKey(RedisKeys.workerHeartbeat(worker.workerId()))).isFalse();
    }

    @Test
    void aJobThatOutlastsTheGraceWindowStaysRunningWithoutAResult() throws Exception {
        UUID stuck = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300);
        promoteAll();
        Worker worker = startWorker(props(1, 30_000, Duration.ofMillis(300)));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(stuck)).isTrue());

        worker.stop();

        // The handler was interrupted, but nothing was reported: the row stays RUNNING until its lease
        // runs out and the reaper (F4) takes over. The entry in jobs:processing is what the reaper scans.
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.wasInterrupted(stuck)).isTrue());
        assertThat(statusOf(stuck)).isEqualTo("RUNNING");
        assertThat(outcomesOf(stuck)).isEmpty();
        assertThat(inProcessing(stuck)).isTrue();
        assertThat(jdbc.queryForObject("select lease_expires_at from jobs where id = ?",
                java.sql.Timestamp.class, stuck)).isNotNull();
        assertThat(jdbc.queryForObject("select locked_by from jobs where id = ?", String.class, stuck))
                .isEqualTo(worker.workerId());
    }

    @Test
    void aZeroGraceStopLeavesRunningJobsAtOnce() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300);
        promoteAll();
        Worker worker = startWorker(props(1, 30_000, Duration.ZERO));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());

        worker.stop();

        assertThat(worker.isRunning()).isFalse();
        assertThat(statusOf(id)).isEqualTo("RUNNING");
        assertThat(outcomesOf(id)).isEmpty();
    }

    @Test
    void stoppingAnIdleWorkerTwiceIsHarmless() {
        Worker worker = startWorker(props(1, 30_000, Duration.ofSeconds(1)));

        worker.stop();
        worker.stop();

        assertThat(worker.isRunning()).isFalse();
    }
}
