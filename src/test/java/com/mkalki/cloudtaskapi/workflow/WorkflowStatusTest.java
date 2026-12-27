package com.mkalki.cloudtaskapi.workflow;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.mkalki.cloudtaskapi.job.JobStatus.BLOCKED;
import static com.mkalki.cloudtaskapi.job.JobStatus.CANCELLED;
import static com.mkalki.cloudtaskapi.job.JobStatus.DEAD;
import static com.mkalki.cloudtaskapi.job.JobStatus.PENDING;
import static com.mkalki.cloudtaskapi.job.JobStatus.QUEUED;
import static com.mkalki.cloudtaskapi.job.JobStatus.RUNNING;
import static com.mkalki.cloudtaskapi.job.JobStatus.SUCCEEDED;
import static com.mkalki.cloudtaskapi.job.JobStatus.UPSTREAM_FAILED;
import static org.assertj.core.api.Assertions.assertThat;

class WorkflowStatusTest {

    @Test
    void anyJobThatCanStillRunKeepsTheWorkflowRunning() {
        assertThat(WorkflowStatus.derive(List.of(SUCCEEDED, BLOCKED))).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(WorkflowStatus.derive(List.of(DEAD, PENDING))).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(WorkflowStatus.derive(List.of(UPSTREAM_FAILED, QUEUED))).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(WorkflowStatus.derive(List.of(CANCELLED, RUNNING))).isEqualTo(WorkflowStatus.RUNNING);
    }

    @Test
    void whenNothingIsLeftToRunTheOutcomeDecides() {
        assertThat(WorkflowStatus.derive(List.of(SUCCEEDED, SUCCEEDED))).isEqualTo(WorkflowStatus.SUCCEEDED);
        assertThat(WorkflowStatus.derive(List.of(SUCCEEDED, CANCELLED))).isEqualTo(WorkflowStatus.CANCELLED);
        assertThat(WorkflowStatus.derive(List.of(DEAD, CANCELLED))).isEqualTo(WorkflowStatus.CANCELLED);
        assertThat(WorkflowStatus.derive(List.of(SUCCEEDED, DEAD, UPSTREAM_FAILED))).isEqualTo(WorkflowStatus.FAILED);
    }
}
