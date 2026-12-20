package com.mkalki.cloudtaskapi.queue;

/** How many entries each Redis job queue holds. Redis is an accelerator, so these are not the source of truth. */
public record QueueDepths(long scheduled, long ready, long processing) {
}
