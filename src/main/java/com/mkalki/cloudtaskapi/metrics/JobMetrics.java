package com.mkalki.cloudtaskapi.metrics;

import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The job counters and timers (PRD FR-7.1). Every process records what it did itself: a worker its attempts, the
 * scheduler the jobs it recovered. Prometheus scrapes every process and Grafana adds them up.
 *
 * <p>Tags are bounded on purpose (AGENTS.md rule 12): {@code type} is a registered handler type or {@code unknown},
 * {@code outcome} is a {@link JobAttemptOutcome} name. Never a job id, user id or payload value.
 *
 * <p>Callers record after their transaction commits, so a rolled-back result is never counted.
 */
@Component
public class JobMetrics {

    static final String EXECUTED = "jobs.executed";
    static final String ATTEMPT_DURATION = "jobs.attempt.duration";
    static final String RETRIES = "jobs.retries";
    static final String LEASE_EXPIRED = "jobs.lease.expired";
    static final String SCHEDULE_LAG = "jobs.schedule.lag";

    /** The type tag of a job whose type has no handler (a row edited by hand, or a handler removed). */
    static final String UNKNOWN_TYPE = "unknown";

    /** Histogram buckets for one attempt: 10 ms up to the 1 hour maximum job timeout. */
    private static final Duration[] DURATION_BUCKETS = {
            Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
            Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(2500), Duration.ofSeconds(5),
            Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(15), Duration.ofHours(1)
    };

    /** Histogram buckets for the time from run_at to RUNNING. The default promote poll is 1 s. */
    private static final Duration[] LAG_BUCKETS = {
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofMinutes(1), Duration.ofMinutes(5)
    };

    private final MeterRegistry registry;
    private final JobHandlerRegistry handlers;
    private final Counter leaseExpired;
    private final Timer scheduleLag;

    public JobMetrics(MeterRegistry registry, JobHandlerRegistry handlers) {
        this.registry = registry;
        this.handlers = handlers;
        this.leaseExpired = Counter.builder(LEASE_EXPIRED)
                .description("Jobs the reaper took back because their worker stopped renewing the lease")
                .register(registry);
        this.scheduleLag = Timer.builder(SCHEDULE_LAG)
                .description("Time from a job's run_at until a worker moved it to RUNNING")
                .serviceLevelObjectives(LAG_BUCKETS)
                .register(registry);
    }

    /**
     * A worker finished an attempt and stored its row: counts it by outcome and records how long the handler ran.
     * FENCED counts too: the handler did run, only its result was ignored.
     */
    public void attemptFinished(String type, JobAttemptOutcome outcome, Duration duration) {
        String typeTag = typeTag(type);
        executed(typeTag, outcome).increment();
        Timer.builder(ATTEMPT_DURATION)
                .description("How long one attempt ran, as stored on its job_attempts row")
                .tag("type", typeTag)
                .serviceLevelObjectives(DURATION_BUCKETS)
                .register(registry)
                .record(duration);
    }

    /**
     * The reaper recovered a job whose lease expired. The attempt counts as WORKER_LOST. Its duration is not
     * recorded: it ends when the reaper noticed, not when the handler stopped.
     */
    public void workerLost(String type) {
        executed(typeTag(type), JobAttemptOutcome.WORKER_LOST).increment();
        leaseExpired.increment();
    }

    /** A failed attempt was given another try (back to PENDING with a backoff). */
    public void retryScheduled(String type) {
        Counter.builder(RETRIES)
                .description("Failed attempts that were scheduled to run again")
                .tag("type", typeTag(type))
                .register(registry)
                .increment();
    }

    /** A worker claimed a job {@code lag} after its run_at. A negative lag (clock skew between hosts) counts as 0. */
    public void scheduleLag(Duration lag) {
        scheduleLag.record(lag.isNegative() ? Duration.ZERO : lag);
    }

    /** The registered handler type, or {@code unknown}, so the number of tag values stays bounded. */
    String typeTag(String type) {
        return type != null && handlers.isRegistered(type) ? type : UNKNOWN_TYPE;
    }

    private Counter executed(String typeTag, JobAttemptOutcome outcome) {
        return Counter.builder(EXECUTED)
                .description("Finished attempts, by job type and outcome")
                .tag("type", typeTag)
                .tag("outcome", outcome.name())
                .register(registry);
    }
}
