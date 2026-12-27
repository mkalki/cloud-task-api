package com.mkalki.cloudtaskapi.workflow;

import com.mkalki.cloudtaskapi.job.JobStatus;

import java.util.Collection;

/** The status of a workflow, derived from the statuses of its jobs (PRD FR-5.5). It is never stored. */
public enum WorkflowStatus {

    /** At least one job is BLOCKED, PENDING, QUEUED or RUNNING. */
    RUNNING,

    /** Every job succeeded. */
    SUCCEEDED,

    /** Nothing is left to run and at least one job was cancelled. */
    CANCELLED,

    /** Nothing is left to run and at least one job is DEAD or UPSTREAM_FAILED. An admin retry can re-open it. */
    FAILED;

    public static WorkflowStatus derive(Collection<JobStatus> jobStatuses) {
        if (jobStatuses.stream().anyMatch(JobStatus.activeStatuses()::contains)) {
            return RUNNING;
        }
        if (jobStatuses.stream().allMatch(status -> status == JobStatus.SUCCEEDED)) {
            return SUCCEEDED;
        }
        if (jobStatuses.contains(JobStatus.CANCELLED)) {
            return CANCELLED;
        }
        return FAILED;
    }
}
