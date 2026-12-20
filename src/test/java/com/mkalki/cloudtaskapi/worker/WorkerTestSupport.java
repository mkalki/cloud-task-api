package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import com.mkalki.cloudtaskapi.job.FailedRun;
import com.mkalki.cloudtaskapi.job.JobFailureService;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.scheduler.JobPromoter;
import com.mkalki.cloudtaskapi.scheduler.JobReaper;
import com.mkalki.cloudtaskapi.scheduler.QueueReconciler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Helpers shared by the worker integration tests. Subclasses carry @WorkerTestContext. */
abstract class WorkerTestSupport extends JobApiTestSupport {

    protected static final Duration PATIENCE = Duration.ofSeconds(30);

    @Autowired
    protected WorkerFactory workerFactory;

    @Autowired
    protected JobPromoter promoter;

    @Autowired
    protected QueueReconciler reconciler;

    @Autowired
    protected QueueService queue;

    @Autowired
    protected StringRedisTemplate redis;

    @Autowired
    protected ControlledHandler controlled;

    @Autowired
    protected JobRunService runService;

    @Autowired
    protected JobReaper reaper;

    @Autowired
    protected JobFailureService failureService;

    @Autowired
    protected Clock clock;

    protected String token;

    private final List<Worker> workers = new ArrayList<>();

    @BeforeEach
    void cleanSlate() throws Exception {
        flushRedis();
        jdbc.update("delete from jobs");
        token = registerAndLogin("worker");
    }

    @AfterEach
    void stopWorkers() {
        // Open every gate first so a stopping worker does not wait for a handler that never returns.
        controlled.openAll();
        workers.forEach(Worker::stop);
        workers.clear();
    }

    /** concurrency jobs at a time, the given lease, and fast polling so tests stay quick. */
    protected static WorkerProperties props(int concurrency, long leaseMs) {
        return props(concurrency, leaseMs, Duration.ofSeconds(5));
    }

    /** Like {@link #props(int, long)} with a chosen shutdown grace period. */
    protected static WorkerProperties props(int concurrency, long leaseMs, Duration shutdownGrace) {
        return new WorkerProperties(
                true, concurrency, leaseMs, 20, 100, shutdownGrace, Duration.ofMillis(100), Duration.ofSeconds(2));
    }

    protected Worker startWorker(WorkerProperties properties) {
        Worker worker = workerFactory.create(properties);
        worker.start();
        workers.add(worker);
        return worker;
    }

    protected UUID submitJob(String userToken, String type, int priority, String payloadJson, int timeoutSeconds)
            throws Exception {
        return submitJob(userToken, type, priority, payloadJson, timeoutSeconds, 3);
    }

    protected UUID submitJob(
            String userToken, String type, int priority, String payloadJson, int timeoutSeconds, int maxAttempts)
            throws Exception {
        String body = """
                {"type": "%s", "priority": %d, "timeoutSeconds": %d, "maxAttempts": %d, "payload": %s}
                """.formatted(type, priority, timeoutSeconds, maxAttempts, payloadJson);
        return UUID.fromString(submitOk(userToken, body));
    }

    protected UUID submitJob(String type, int priority, String payloadJson) throws Exception {
        return submitJob(token, type, priority, payloadJson, 300);
    }

    /** Runs the promoter until nothing more is due: every submitted job becomes QUEUED and ready. */
    protected void promoteAll() {
        while (!promoter.promoteDue().isEmpty()) {
            // keep going
        }
    }

    protected String statusOf(UUID id) {
        return jdbc.queryForObject("select status from jobs where id = ?", String.class, id);
    }

    protected List<String> outcomesOf(UUID id) {
        return jdbc.queryForList("select outcome from job_attempts where job_id = ? order by id", String.class, id);
    }

    protected boolean inReady(UUID id) {
        return redis.opsForZSet().score(RedisKeys.READY, id.toString()) != null;
    }

    protected boolean inProcessing(UUID id) {
        return redis.opsForZSet().score(RedisKeys.PROCESSING, id.toString()) != null;
    }

    protected void awaitStatus(UUID id, String expected) {
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(statusOf(id)).isEqualTo(expected));
    }

    protected int attemptRows(UUID id) {
        return jdbc.queryForObject("select count(*) from job_attempts where job_id = ?", Integer.class, id);
    }

    /**
     * Keeps promoting due jobs while it waits, so a retry that became due is queued and a worker takes it.
     * It also reconciles, like the scheduler's timer does: a worker can claim an id between the promoter's Redis
     * step and its SQL step, drop the claim because the row is still PENDING, and leave a QUEUED row that is in
     * no queue. The reconciler puts it back in jobs:ready.
     */
    protected void awaitStatusPromoting(UUID id, String expected) {
        await().atMost(PATIENCE).untilAsserted(() -> {
            promoter.promoteDue();
            reconciler.reconcile();
            assertThat(statusOf(id)).isEqualTo(expected);
        });
    }

    /** Keeps running the reaper while it waits for the lease to expire and the job to be recovered. */
    protected void awaitReaped(UUID id, String expected) {
        await().atMost(PATIENCE).untilAsserted(() -> {
            reaper.reap();
            assertThat(statusOf(id)).isEqualTo(expected);
        });
    }

    protected void awaitLeaseExpired(UUID id) {
        await().atMost(PATIENCE).until(() -> {
            Timestamp lease = jdbc.queryForObject(
                    "select lease_expires_at from jobs where id = ?", Timestamp.class, id);
            return lease != null && lease.toInstant().isBefore(clock.instant());
        });
    }

    /**
     * A run whose worker vanishes: the job is RUNNING under the worker id "dead-worker", the entry is in
     * jobs:processing, and nobody ever renews the lease or reports a result.
     */
    protected ClaimedJob startAbandonedRun(UUID id, long leaseMs) {
        awaitQueued(id);
        assertThat(queue.claim(clock.millis() + leaseMs)).contains(id);
        return runService.claim(id, "dead-worker", leaseMs).orElseThrow();
    }

    /** Promotes due jobs until this one is QUEUED. A retry becomes due after its (short, in tests) backoff. */
    protected void awaitQueued(UUID id) {
        awaitStatusPromoting(id, "QUEUED");
    }

    protected static FailedRun failedRun(ClaimedJob run) {
        return new FailedRun(
                run.id(), run.type(), run.attempt(), run.maxAttempts(), run.priority(), run.workerId(), run.startedAt());
    }

    protected boolean inScheduled(UUID id, int priority) {
        return redis.opsForZSet().score(RedisKeys.SCHEDULED, RedisKeys.scheduledMember(priority, id)) != null;
    }

    protected void flushRedis() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
    }
}
