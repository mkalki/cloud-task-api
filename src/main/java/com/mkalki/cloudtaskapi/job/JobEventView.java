package com.mkalki.cloudtaskapi.job;

import java.util.UUID;

/** The few job columns a real-time event carries, so the publisher never loads payloads or error text. */
public interface JobEventView {

    UUID getId();

    /** Null for a standalone job. */
    UUID getWorkflowId();

    Long getOwnerId();

    String getType();

    int getAttempt();
}
