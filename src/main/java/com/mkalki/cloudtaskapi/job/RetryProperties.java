package com.mkalki.cloudtaskapi.job;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Settings under {@code cloudtask.jobs.retry.*}.
 *
 * @param baseDelay the longest wait after the first failure; the longest wait doubles with every further failure
 * @param maxDelay  the longest wait there ever is (the cap of the doubling)
 */
@ConfigurationProperties(prefix = "cloudtask.jobs.retry")
public record RetryProperties(
        @DefaultValue("2s") Duration baseDelay,
        @DefaultValue("5m") Duration maxDelay
) {

    public RetryProperties {
        if (baseDelay.toMillis() < 1) {
            throw new IllegalArgumentException("cloudtask.jobs.retry.base-delay must be at least 1 millisecond");
        }
        if (maxDelay.compareTo(baseDelay) < 0) {
            throw new IllegalArgumentException("cloudtask.jobs.retry.max-delay cannot be shorter than base-delay");
        }
    }
}
