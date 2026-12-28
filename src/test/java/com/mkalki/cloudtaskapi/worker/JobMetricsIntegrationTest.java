package com.mkalki.cloudtaskapi.worker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The F7 meters after real jobs ran on a real worker (PostgreSQL and Redis in Testcontainers).
 *
 * <p>All worker tests share one Spring context and so one meter registry: counters are compared before and after.
 * The gauge cache is 0 s in the test properties, so a gauge always shows the current value.
 */
@WorkerTestContext
class JobMetricsIntegrationTest extends WorkerTestSupport {

    private static final Pattern UUID_LIKE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /**
     * Our tags, plus "le": the upper bound of a histogram bucket. Its values are the fixed bucket list in JobMetrics,
     * so it is bounded too (Prometheus uses the same label on the _bucket series).
     */
    private static final Set<String> ALLOWED_TAG_KEYS = Set.of("type", "outcome", "queue", "le");

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private MdcRecordingHandler mdcHandler;

    private double executed(String type, String outcome) {
        Counter counter = registry.find("jobs.executed").tag("type", type).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private double retries(String type) {
        Counter counter = registry.find("jobs.retries").tag("type", type).counter();
        return counter == null ? 0 : counter.count();
    }

    private double leaseExpired() {
        Counter counter = registry.find("jobs.lease.expired").counter();
        return counter == null ? 0 : counter.count();
    }

    private long durations(String type) {
        Timer timer = registry.find("jobs.attempt.duration").tag("type", type).timer();
        return timer == null ? 0 : timer.count();
    }

    private long lagSamples() {
        Timer timer = registry.find("jobs.schedule.lag").timer();
        return timer == null ? 0 : timer.count();
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private double queueDepth(String queue) {
        return registry.get("jobs.queue.depth").tag("queue", queue).gauge().value();
    }

    @Test
    void countersAndTimersFollowAMixOfSucceedingRetriedAndDeadJobs() throws Exception {
        double demoSucceededBefore = executed("demo.work", "SUCCEEDED");
        double flakyFailedBefore = executed(FlakyHandler.TYPE, "FAILED");
        double flakySucceededBefore = executed(FlakyHandler.TYPE, "SUCCEEDED");
        double flakyRetriesBefore = retries(FlakyHandler.TYPE);
        long flakyDurationsBefore = durations(FlakyHandler.TYPE);
        long lagBefore = lagSamples();

        List<UUID> succeeding = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            succeeding.add(submitJob("demo.work", 5, "{\"durationMs\": 10}"));
        }
        // Fail once, then succeed: 2 runs and 1 retry each.
        UUID flakyA = submitJob(token, FlakyHandler.TYPE, 5, "{\"failUntilAttempt\": 2}", 300, 3);
        UUID flakyB = submitJob(token, FlakyHandler.TYPE, 5, "{\"failUntilAttempt\": 2}", 300, 3);
        // Always fails, 2 attempts: 2 runs, 1 retry, then DEAD.
        UUID doomed = submitJob(token, FlakyHandler.TYPE, 5, "{}", 300, 2);
        promoteAll();
        startWorker(props(2, 30_000));

        for (UUID id : succeeding) {
            awaitStatusPromoting(id, "SUCCEEDED");
        }
        awaitStatusPromoting(flakyA, "SUCCEEDED");
        awaitStatusPromoting(flakyB, "SUCCEEDED");
        awaitStatusPromoting(doomed, "DEAD");

        assertThat(executed("demo.work", "SUCCEEDED") - demoSucceededBefore).isEqualTo(6);
        assertThat(executed(FlakyHandler.TYPE, "FAILED") - flakyFailedBefore).isEqualTo(4);
        assertThat(executed(FlakyHandler.TYPE, "SUCCEEDED") - flakySucceededBefore).isEqualTo(2);
        assertThat(retries(FlakyHandler.TYPE) - flakyRetriesBefore).isEqualTo(3);
        assertThat(durations(FlakyHandler.TYPE) - flakyDurationsBefore).isEqualTo(6);
        // One schedule-lag sample per claim: 6 + 2 * 2 + 2.
        assertThat(lagSamples() - lagBefore).isEqualTo(12);

        Integer deadRows = jdbc.queryForObject("select count(*) from jobs where status = 'DEAD'", Integer.class);
        assertThat(gauge("jobs.dead")).isEqualTo(deadRows.doubleValue()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void noMeterOfThisFeatureCarriesAnIdOrAnUnexpectedTag() throws Exception {
        UUID ok = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        UUID failing = submitJob(token, FlakyHandler.TYPE, 5, "{}", 300, 1);
        promoteAll();
        Worker worker = startWorker(props(1, 30_000));
        awaitStatus(ok, "SUCCEEDED");
        awaitStatus(failing, "DEAD");

        List<Meter> ours = registry.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("jobs.") || m.getId().getName().startsWith("workers."))
                .toList();
        assertThat(ours).isNotEmpty();
        for (Meter meter : ours) {
            for (Tag tag : meter.getId().getTags()) {
                assertThat(tag.getKey()).as(meter.getId().getName()).isIn(ALLOWED_TAG_KEYS);
                assertThat(UUID_LIKE.matcher(tag.getValue()).find()).as(meter.getId() + " looks like an id").isFalse();
                assertThat(tag.getValue()).doesNotContain(worker.workerId());
            }
        }
    }

    @Test
    void aJobWhoseWorkerVanishedCountsAsLeaseExpiredWorkerLostAndARetry() throws Exception {
        double leaseBefore = leaseExpired();
        double lostBefore = executed(FlakyHandler.TYPE, "WORKER_LOST");
        double retriesBefore = retries(FlakyHandler.TYPE);
        long durationsBefore = durations(FlakyHandler.TYPE);
        UUID id = submitJob(token, FlakyHandler.TYPE, 5, "{}", 300, 3);

        startAbandonedRun(id, 200);
        awaitLeaseExpired(id);
        awaitReaped(id, "PENDING");

        assertThat(leaseExpired() - leaseBefore).isEqualTo(1);
        assertThat(executed(FlakyHandler.TYPE, "WORKER_LOST") - lostBefore).isEqualTo(1);
        assertThat(retries(FlakyHandler.TYPE) - retriesBefore).isEqualTo(1);
        assertThat(durations(FlakyHandler.TYPE)).as("no duration for a lost run").isEqualTo(durationsBefore);
    }

    @Test
    void theGaugesShowTheQueuesAndTheLiveWorkers() throws Exception {
        String delayed = """
                {"type": "demo.work", "delaySeconds": 3600, "payload": {"durationMs": 10}}
                """;
        submitOk(token, delayed);
        submitOk(token, delayed);
        UUID now = submitJob("demo.work", 5, "{\"durationMs\": 10}");
        promoteAll();

        assertThat(queueDepth("scheduled")).isEqualTo(2);
        assertThat(queueDepth("ready")).isEqualTo(1);
        assertThat(queueDepth("processing")).isZero();
        assertThat(gauge("workers.active")).isZero();

        startWorker(props(1, 30_000));
        awaitStatus(now, "SUCCEEDED");

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(gauge("workers.active")).isEqualTo(1));
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(queueDepth("ready")).isZero());
        assertThat(queueDepth("scheduled")).isEqualTo(2);
    }

    @Test
    void handlerLogLinesCarryTheJobIdTheAttemptAndTheWorkerId() throws Exception {
        UUID id = submitJob(MdcRecordingHandler.TYPE, 5, "{}");
        promoteAll();
        Worker worker = startWorker(props(1, 30_000));

        awaitStatus(id, "SUCCEEDED");

        assertThat(mdcHandler.mdcOf(id))
                .containsEntry("jobId", id.toString())
                .containsEntry("attempt", "1")
                .containsEntry("workerId", worker.workerId());
    }
}
