package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.mkalki.cloudtaskapi.job.JobStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * One job status change, as sent over Redis Pub/Sub and on to the browser. It carries no payload, no error text and
 * no webhook URL: they can hold personal data or secrets, and the browser reads what it needs over REST, where the
 * ownership checks apply.
 *
 * <p>The API never forwards the Redis message as it arrived: it reads it into this record and sends the record.
 * Any other field in the message (say a publisher bug added {@code payload}) is ignored, so it cannot reach a browser.
 *
 * @param workflowId null (and left out of the JSON) for a standalone job
 * @param ownerId    decides who receives the event; the API forwards it to that user's sessions only
 * @param ts         when the event was published, not when the row changed
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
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
