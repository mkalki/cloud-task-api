package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.queue.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The worker:{id}:hb key: written while the worker lives, gone soon after it stops or crashes. */
@WorkerTestContext
class WorkerHeartbeatIntegrationTest extends WorkerTestSupport {

    @Autowired
    private WorkerHeartbeats heartbeats;

    private List<String> liveIds() {
        return heartbeats.listLive().stream().map(WorkerStatus::workerId).toList();
    }

    @Test
    void aRunningWorkerPublishesAHeartbeatWithATtl() {
        Worker worker = startWorker(props(3, 30_000));

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(liveIds()).containsExactly(worker.workerId()));

        WorkerStatus status = heartbeats.listLive().get(0);
        assertThat(status.concurrency()).isEqualTo(3);
        assertThat(status.startedAt()).isNotNull();
        Long ttlSeconds = redis.getExpire(RedisKeys.workerHeartbeat(worker.workerId()));
        assertThat(ttlSeconds).as("the key expires by itself, TTL is 2 s in these tests").isBetween(1L, 2L);
    }

    @Test
    void theHeartbeatIsRefreshedLongerThanItsTtl() {
        Worker worker = startWorker(props(1, 30_000));

        // The TTL is 2 s. Staying listed for 4 s is only possible if the worker keeps rewriting the key.
        await().atMost(PATIENCE).during(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(liveIds()).containsExactly(worker.workerId()));
    }

    @Test
    void theHeartbeatShowsHowManyJobsTheWorkerRuns() throws Exception {
        UUID id = submitJob(token, ControlledHandler.TYPE, 5, "{}", 300);
        promoteAll();
        Worker worker = startWorker(props(2, 30_000));

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(controlled.hasStarted(id)).isTrue());
        await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(heartbeats.listLive()).singleElement().satisfies(status -> {
                    assertThat(status.workerId()).isEqualTo(worker.workerId());
                    assertThat(status.runningJobs()).isEqualTo(1);
                }));

        controlled.open(id);
        awaitStatus(id, "SUCCEEDED");
        await().atMost(PATIENCE).untilAsserted(() ->
                assertThat(heartbeats.listLive()).singleElement().satisfies(status ->
                        assertThat(status.runningJobs()).isZero()));
    }

    @Test
    void aWorkerThatStopsOnPurposeRemovesItsKeyAtOnce() {
        Worker worker = startWorker(props(1, 30_000));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(liveIds()).containsExactly(worker.workerId()));

        worker.stop();

        assertThat(liveIds()).isEmpty();
        assertThat(redis.hasKey(RedisKeys.workerHeartbeat(worker.workerId()))).isFalse();
    }

    @Test
    void theKeyOfACrashedWorkerExpiresOnItsOwn() {
        // A crashed worker never removes its key and never refreshes it. Simulate that with one write.
        String crashedId = "crashed-" + UUID.randomUUID().toString().substring(0, 6);
        heartbeats.publish(new WorkerStatus(crashedId, Instant.now(), 2, 4, Instant.now()), Duration.ofSeconds(1));
        assertThat(liveIds()).contains(crashedId);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(liveIds()).doesNotContain(crashedId));
    }

    @Test
    void anUnreadableHeartbeatValueIsSkippedAndTheOthersStillListed() {
        Worker worker = startWorker(props(1, 30_000));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(liveIds()).containsExactly(worker.workerId()));
        redis.opsForValue().set(RedisKeys.workerHeartbeat("garbage"), "not json", Duration.ofSeconds(30));

        assertThat(liveIds()).containsExactly(worker.workerId());
    }

    @Test
    void theHeartbeatPatternMatchesOnlyHeartbeatKeys() {
        redis.opsForValue().set("worker:something:else", "x", Duration.ofSeconds(30));
        redis.opsForValue().set("jobs:ready:hb", "x", Duration.ofSeconds(30));

        assertThat(heartbeats.listLive()).isEmpty();
    }
}
