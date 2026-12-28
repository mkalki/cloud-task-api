package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobFailureService;
import com.mkalki.cloudtaskapi.job.JobMdc;
import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import com.mkalki.cloudtaskapi.queue.QueueService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One worker: a poll loop that claims jobs while it has a free slot, and a bounded thread pool that
 * runs them. A SmartLifecycle bean, so starting it never blocks application startup.
 *
 * <p>A slot is taken before a job is claimed, so a job is never claimed that this worker cannot start.
 * With no job ready the loop waits {@code poll-min-ms}, doubling up to {@code poll-max-ms}.
 *
 * <p>Stopping: no new claims, then up to {@code cloudtask.worker.shutdown-grace} for running jobs to
 * finish. What is still running is interrupted and reports nothing; its lease expires and the
 * reaper of F4 recovers the job. Leases keep being renewed during the wait.
 *
 * <p>Heartbeat: from start until the end of stop() the worker rewrites a Redis key with a short TTL
 * (see {@link WorkerHeartbeats}). The key is for display only; job recovery uses the job lease.
 */
public class Worker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    private static final long SLOT_WAIT_MS = 100;

    private final String workerId;
    private final WorkerProperties properties;
    private final QueueService queueService;
    private final JobRunService runService;
    private final JobFailureService failureService;
    private final JobRepository jobRepository;
    private final JobHandlerRegistry registry;
    private final WorkerHeartbeats heartbeats;
    private final Clock clock;

    private final AtomicBoolean running = new AtomicBoolean();
    private final Semaphore slots;
    private final AtomicInteger runningJobs = new AtomicInteger();

    private ThreadPoolExecutor jobPool;
    private ExecutorService handlerPool;
    private ScheduledThreadPoolExecutor leaseTimer;
    private ScheduledThreadPoolExecutor heartbeatTimer;
    private volatile Instant startedAt;
    private JobAttemptRunner runner;
    private Thread pollThread;

    Worker(
            String workerId,
            WorkerProperties properties,
            QueueService queueService,
            JobRunService runService,
            JobFailureService failureService,
            JobRepository jobRepository,
            JobHandlerRegistry registry,
            WorkerHeartbeats heartbeats,
            Clock clock
    ) {
        this.workerId = workerId;
        this.properties = properties;
        this.queueService = queueService;
        this.runService = runService;
        this.failureService = failureService;
        this.jobRepository = jobRepository;
        this.registry = registry;
        this.heartbeats = heartbeats;
        this.clock = clock;
        this.slots = new Semaphore(properties.concurrency());
    }

    public String workerId() {
        return workerId;
    }

    /**
     * Jobs this worker is running right now. Counted in {@link #runJob}, not from the free slots: the poll loop
     * holds a slot while it asks Redis for a job, and that is not a running job.
     */
    public int activeJobs() {
        return runningJobs.get();
    }

    @Override
    public synchronized void start() {
        if (running.get()) {
            return;
        }
        int concurrency = properties.concurrency();
        jobPool = new ThreadPoolExecutor(
                concurrency, concurrency, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(concurrency), threads("job"));
        // One handler thread per running job. A handler that ignores an interrupt keeps its thread,
        // so this pool is not capped: capping it would make the next job wait behind a stuck one.
        handlerPool = Executors.newCachedThreadPool(threads("handler"));
        leaseTimer = new ScheduledThreadPoolExecutor(2, threads("lease"));
        leaseTimer.setRemoveOnCancelPolicy(true);
        runner = new JobAttemptRunner(
                workerId, properties, queueService, runService, failureService, jobRepository, registry, clock,
                handlerPool, leaseTimer);

        running.set(true);
        startedAt = clock.instant();
        heartbeatTimer = new ScheduledThreadPoolExecutor(1, threads("heartbeat"));
        heartbeatTimer.scheduleWithFixedDelay(
                this::publishHeartbeat, 0, properties.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);
        pollThread = threads("poll").newThread(this::pollLoop);
        pollThread.start();
        log.info("worker started workerId={} concurrency={} leaseMs={} shutdownGraceMs={}",
                workerId, properties.concurrency(), properties.leaseMs(), properties.shutdownGrace().toMillis());
    }

    @Override
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        try {
            // The loop wakes at least every poll-max-ms, sees running == false and leaves.
            pollThread.join(properties.pollMaxMs() + 2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (pollThread.isAlive()) {
            pollThread.interrupt();
        }

        long graceMs = properties.shutdownGrace().toMillis();
        log.info("worker stopping, waiting for running jobs workerId={} runningJobs={} graceMs={}",
                workerId, activeJobs(), graceMs);
        jobPool.shutdown();
        try {
            if (!jobPool.awaitTermination(graceMs, TimeUnit.MILLISECONDS)) {
                log.warn("worker stopping with jobs still running, their leases will expire workerId={} runningJobs={}",
                        workerId, activeJobs());
                jobPool.shutdownNow();
                jobPool.awaitTermination(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            jobPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        handlerPool.shutdownNow();
        leaseTimer.shutdownNow();
        // shutdown(), not shutdownNow(): a write in progress finishes, and no further tick runs.
        heartbeatTimer.shutdown();
        try {
            // Let a heartbeat that is mid-write finish, or it could re-create the key after we delete it.
            heartbeatTimer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        removeHeartbeat();
        log.info("worker stopped workerId={}", workerId);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void pollLoop() {
        // This thread only ever works for this worker, so the key stays for the thread's whole life.
        MDC.put(JobMdc.WORKER_ID, workerId);
        long pauseMs = properties.pollMinMs();
        while (running.get()) {
            try {
                if (!slots.tryAcquire(SLOT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            boolean idle = false;
            boolean handedOver = false;
            try {
                Optional<UUID> id = queueService.claim(clock.millis() + properties.leaseMs());
                if (id.isEmpty()) {
                    idle = true;
                } else {
                    try (JobMdc ignored = JobMdc.put(id.get(), null, null)) {
                        handedOver = runClaimed(id.get());
                    }
                }
            } catch (RuntimeException e) {
                log.warn("poll failed, backing off workerId={}: {}", workerId, e.toString());
                idle = true;
            } finally {
                if (!handedOver) {
                    slots.release();
                }
            }

            if (idle) {
                if (!pause(pauseMs)) {
                    return;
                }
                pauseMs = Math.min(pauseMs * 2, properties.pollMaxMs());
            } else {
                pauseMs = properties.pollMinMs();
            }
        }
    }

    /**
     * The job is in jobs:processing. Now the database decides: one conditional update QUEUED to RUNNING.
     *
     * @return true if the job was handed to the pool (the slot is then released when it ends)
     */
    private boolean runClaimed(UUID id) {
        Optional<ClaimedJob> claimed;
        try {
            claimed = runService.claim(id, workerId, properties.leaseMs());
        } catch (RuntimeException e) {
            // Database trouble after the Redis claim. Give the job back; the reconciler puts a QUEUED row into ready again.
            releaseQuietly(id);
            throw e;
        }

        if (claimed.isEmpty()) {
            // Cancelled or finished, or still PENDING because the promoter has not finished its SQL step.
            // The reconciler restores a PENDING job within its interval.
            queueService.release(id);
            log.info("claim dropped, the row is not QUEUED jobId={} workerId={}", id, workerId);
            return false;
        }

        ClaimedJob job = claimed.get();
        try (JobMdc ignored = JobMdc.put(null, job.attempt(), null)) {
            log.info("job claimed jobId={} type={} attempt={} workerId={}",
                    job.id(), job.type(), job.attempt(), workerId);
        }
        try {
            jobPool.execute(() -> runJob(job));
        } catch (RejectedExecutionException e) {
            // The worker is stopping. The row stays RUNNING and its lease expires.
            log.warn("worker is stopping, job not started jobId={} workerId={}", job.id(), workerId);
            return false;
        }
        return true;
    }

    private void runJob(ClaimedJob job) {
        runningJobs.incrementAndGet();
        try (JobMdc ignored = JobMdc.put(job.id(), job.attempt(), workerId)) {
            runner.run(job);
        } catch (RuntimeException e) {
            log.error("job run failed unexpectedly jobId={} type={} attempt={} workerId={}: {}",
                    job.id(), job.type(), job.attempt(), workerId, e.toString());
        } finally {
            runningJobs.decrementAndGet();
            slots.release();
        }
    }

    private void publishHeartbeat() {
        try (JobMdc ignored = JobMdc.forWorker(workerId)) {
            heartbeats.publish(
                    new WorkerStatus(workerId, startedAt, activeJobs(), properties.concurrency(), clock.instant()),
                    properties.heartbeatTtl());
        } catch (RuntimeException e) {
            // Redis trouble must not stop the timer or the worker. The next tick tries again.
            log.warn("heartbeat failed workerId={}: {}", workerId, e.toString());
        }
    }

    private void removeHeartbeat() {
        try {
            heartbeats.remove(workerId);
        } catch (RuntimeException e) {
            log.warn("could not remove the heartbeat of workerId={}, it expires by itself: {}", workerId, e.toString());
        }
    }

    private void releaseQuietly(UUID id) {
        try {
            queueService.release(id);
        } catch (RuntimeException e) {
            log.warn("could not remove jobId={} from jobs:processing: {}", id, e.toString());
        }
    }

    /** @return false if the thread was interrupted and should leave the loop */
    private boolean pause(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private ThreadFactory threads(String role) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "worker-" + workerId + "-" + role + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
