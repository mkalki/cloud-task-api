package com.mkalki.cloudtaskapi.schedule.exception;

/** Thrown when a schedule does not exist or belongs to another user (both return 404). */
public class ScheduleNotFoundException extends RuntimeException {
    public ScheduleNotFoundException(String message) {
        super(message);
    }
}
