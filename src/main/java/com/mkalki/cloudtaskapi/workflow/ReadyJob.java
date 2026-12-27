package com.mkalki.cloudtaskapi.workflow;

import java.time.Instant;
import java.util.UUID;

/** A workflow job that just became PENDING and must be put in jobs:scheduled once its transaction has committed. */
public record ReadyJob(UUID id, int priority, Instant runAt) {
}
