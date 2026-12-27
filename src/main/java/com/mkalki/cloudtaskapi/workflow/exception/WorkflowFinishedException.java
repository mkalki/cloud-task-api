package com.mkalki.cloudtaskapi.workflow.exception;

/** The workflow has no unfinished job left, so it cannot be cancelled (409). */
public class WorkflowFinishedException extends RuntimeException {
    public WorkflowFinishedException(String message) {
        super(message);
    }
}
