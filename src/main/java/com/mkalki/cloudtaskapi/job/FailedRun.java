package com.mkalki.cloudtaskapi.job;

import java.time.Instant;
import java.util.UUID;

/**
 * One run of a job that ended without success: what {@link JobFailureService} needs to decide between
 * retry and DEAD and to write the fenced update. {@code attempt} and {@code workerId} are the fence.
 */
public record FailedRun(
        UUID jobId,
        String type,
        int attempt,
        int maxAttempts,
        int priority,
        String workerId,
        Instant startedAt
) {
}
