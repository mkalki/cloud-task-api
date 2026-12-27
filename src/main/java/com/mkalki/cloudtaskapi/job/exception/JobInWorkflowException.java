package com.mkalki.cloudtaskapi.job.exception;

/**
 * The request acts on one job of a workflow, but only the workflow as a whole may do that (409).
 * Cancelling or deleting a single job would leave its children waiting for a parent that never succeeds.
 */
public class JobInWorkflowException extends RuntimeException {
    public JobInWorkflowException(String message) {
        super(message);
    }
}
