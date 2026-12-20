package com.mkalki.cloudtaskapi.job.exception;

/** Thrown when the submitting user may not use something in a job request, for example an admin-only scope (403). */
public class JobForbiddenException extends RuntimeException {
    public JobForbiddenException(String message) {
        super(message);
    }
}
