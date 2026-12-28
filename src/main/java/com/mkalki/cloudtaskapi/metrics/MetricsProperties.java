package com.mkalki.cloudtaskapi.metrics;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Settings under cloudtask.metrics.*.
 *
 * @param gaugeCacheTtl how long a gauge reuses its last Redis or PostgreSQL reading (queue depths, DEAD count,
 *                      live workers) before it reads again
 */
@ConfigurationProperties(prefix = "cloudtask.metrics")
public record MetricsProperties(
        @DefaultValue("5s") Duration gaugeCacheTtl
) {
}
