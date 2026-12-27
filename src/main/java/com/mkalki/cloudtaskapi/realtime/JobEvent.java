package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mkalki.cloudtaskapi.job.JobStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * One job status change, as sent over Redis Pub/Sub and on to the browser. It carries no payload and no error
 * text: both can hold personal data, and the browser reads them over REST when it needs them.
 *
 * @param workflowId null (and left out of the JSON) for a standalone job
 * @param ownerId    decides who receives the event; the API forwards it to that user's sessions only
 * @param ts         when the event was published, not when the row changed
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record JobEvent(
        UUID jobId,
        UUID workflowId,
        Long ownerId,
        String type,
        JobStatus status,
        int attempt,
        Instant ts
) {
}
