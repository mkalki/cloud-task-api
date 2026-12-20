package com.mkalki.cloudtaskapi.worker.dto;

import com.mkalki.cloudtaskapi.worker.WorkerStatus;

import java.time.Instant;

/**
 * One live worker as the admin API shows it.
 *
 * @param runningJobs     jobs the worker was running at its last heartbeat
 * @param lastHeartbeatAt when that heartbeat was written
 */
public record WorkerResponse(
        String id,
        Instant startedAt,
        int runningJobs,
        int concurrency,
        Instant lastHeartbeatAt
) {

    public static WorkerResponse from(WorkerStatus status) {
        return new WorkerResponse(
                status.workerId(),
                status.startedAt(),
                status.runningJobs(),
                status.concurrency(),
                status.heartbeatAt());
    }
}
