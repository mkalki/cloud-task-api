package com.mkalki.cloudtaskapi.schedule.exception;

/** Thrown when a user already has the maximum number of schedules (429). */
public class ScheduleLimitExceededException extends RuntimeException {
    public ScheduleLimitExceededException(String message) {
        super(message);
    }
}
