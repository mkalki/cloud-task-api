package com.mkalki.cloudtaskapi.metrics;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Settings under cloudtask.metrics.*.
 *
 * @param gaugeCacheTtl    how long a gauge reuses its last Redis or PostgreSQL reading (queue depths, DEAD count,
 *                         live workers) before it reads again
 * @param gaugeReadTimeout how long a scrape waits for one such reading before it reports NaN. Three readings, so a
 *                         scrape waits at most three times this; keep that well below the Prometheus scrape timeout
 *                         (10 s by default)
 */
@ConfigurationProperties(prefix = "cloudtask.metrics")
public record MetricsProperties(
        @DefaultValue("5s") Duration gaugeCacheTtl,
        @DefaultValue("1s") Duration gaugeReadTimeout
) {
}
