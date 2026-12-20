package com.mkalki.cloudtaskapi.job.exception;

/** Thrown when an administrator retries or deletes a job that is not DEAD (409). */
public class JobNotDeadException extends RuntimeException {
    public JobNotDeadException(String message) {
        super(message);
    }
}
