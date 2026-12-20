package com.mkalki.cloudtaskapi.job.handler;

/**
 * Thrown by a handler when retrying cannot help (for example an HTTP 4xx answer or an invalid
 * payload). Such a job goes straight to DEAD, whatever attempts it has left. Any other exception is
 * retried with backoff until max_attempts is reached.
 */
public class PermanentJobFailure extends RuntimeException {

    public PermanentJobFailure(String message) {
        super(message);
    }

    public PermanentJobFailure(String message, Throwable cause) {
        super(message, cause);
    }
}
