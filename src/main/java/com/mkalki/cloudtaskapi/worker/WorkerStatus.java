package com.mkalki.cloudtaskapi.worker;

import java.time.Instant;

/**
 * What a worker publishes in its heartbeat key. The numbers are as of {@code heartbeatAt}, so
 * {@code runningJobs} can be a few seconds old.
 */
public record WorkerStatus(
        String workerId,
        Instant startedAt,
        int runningJobs,
        int concurrency,
        Instant heartbeatAt
) {
}
