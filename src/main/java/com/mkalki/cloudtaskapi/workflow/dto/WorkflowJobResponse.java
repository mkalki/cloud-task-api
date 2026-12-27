package com.mkalki.cloudtaskapi.workflow.dto;

import com.mkalki.cloudtaskapi.job.JobStatus;

import java.time.Instant;
import java.util.UUID;

/** One node of a workflow. {@code pendingParents} is how many parents a BLOCKED job still waits for. */
public record WorkflowJobResponse(
        String key,
        UUID jobId,
        String type,
        JobStatus status,
        int priority,
        int attempt,
        int maxAttempts,
        int pendingParents,
        String lastError,
        Instant startedAt,
        Instant finishedAt
) {
}
