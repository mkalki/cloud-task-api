package com.mkalki.cloudtaskapi.workflow.dto;

import com.mkalki.cloudtaskapi.workflow.WorkflowStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A workflow with every job's status and the edges. Payloads are left out; GET /api/v1/jobs/{jobId} has them. */
public record WorkflowResponse(
        UUID id,
        String name,
        WorkflowStatus status,
        Instant createdAt,
        List<WorkflowJobResponse> jobs,
        List<DependencyRequest> dependencies
) {
}
