package com.mkalki.cloudtaskapi.workflow.exception;

/** No such workflow for this user (404). Another user's workflow looks the same as a missing one. */
public class WorkflowNotFoundException extends RuntimeException {
    public WorkflowNotFoundException(String message) {
        super(message);
    }
}
