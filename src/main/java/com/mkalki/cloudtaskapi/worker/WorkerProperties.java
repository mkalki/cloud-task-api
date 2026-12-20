package com.mkalki.cloudtaskapi.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Settings under cloudtask.worker.*.
 *
 * @param enabled     starts one worker automatically in the worker profile (tests switch it off
 *                    and create workers themselves through {@link WorkerFactory})
 * @param concurrency jobs one worker runs at the same time
 * @param leaseMs     how long a claim holds a job before the lease must be renewed
 * @param pollMinMs   pause between polls right after work was found
 * @param pollMaxMs   longest pause between polls while the queue stays empty
 * @param shutdownGrace     how long a stopping worker waits for running jobs before it leaves them
 *                          RUNNING (their lease expires and the F4 reaper recovers them)
 * @param heartbeatInterval how often the worker rewrites its heartbeat key
 * @param heartbeatTtl      how long the heartbeat key lives without a refresh
 */
@ConfigurationProperties(prefix = "cloudtask.worker")
public record WorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("4") int concurrency,
        @DefaultValue("30000") long leaseMs,
        @DefaultValue("200") long pollMinMs,
        @DefaultValue("1000") long pollMaxMs,
        @DefaultValue("30s") Duration shutdownGrace,
        @DefaultValue("5s") Duration heartbeatInterval,
        @DefaultValue("15s") Duration heartbeatTtl
) {

    public WorkerProperties {
        if (concurrency < 1) {
            throw new IllegalArgumentException("cloudtask.worker.concurrency must be at least 1");
        }
        if (leaseMs < 100) {
            throw new IllegalArgumentException("cloudtask.worker.lease-ms must be at least 100");
        }
        if (pollMinMs < 1 || pollMaxMs < pollMinMs) {
            throw new IllegalArgumentException(
                    "cloudtask.worker.poll-min-ms must be at least 1 and not above poll-max-ms");
        }
        if (shutdownGrace.isNegative()) {
            throw new IllegalArgumentException("cloudtask.worker.shutdown-grace cannot be negative");
        }
        if (heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalArgumentException("cloudtask.worker.heartbeat-interval must be positive");
        }
        if (heartbeatTtl.compareTo(heartbeatInterval) <= 0) {
            throw new IllegalArgumentException(
                    "cloudtask.worker.heartbeat-ttl must be longer than heartbeat-interval");
        }
    }

    /** The lease is renewed three times per lease period, so one missed renewal is survivable. */
    public long renewIntervalMs() {
        return leaseMs / 3;
    }
}
