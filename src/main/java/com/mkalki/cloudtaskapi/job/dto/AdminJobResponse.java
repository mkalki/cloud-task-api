package com.mkalki.cloudtaskapi.job.dto;

import com.mkalki.cloudtaskapi.job.JobStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * A job as an administrator sees it: the summary fields plus the owner. The payload is left out on purpose,
 * because it may contain the owner's personal data and an operator does not need it to retry or delete a job.
 */
public record AdminJobResponse(
        UUID id,
        Long ownerId,
        String type,
        JobStatus status,
        int priority,
        int attempt,
        int maxAttempts,
        Instant runAt,
        String lastError,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt
) {
}
