package com.mkalki.cloudtaskapi.metrics;

import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The names Prometheus sees (PRD FR-7.1) and the bounded tags, checked on a real Prometheus registry. */
class JobMetricsTest {

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final JobMetrics metrics = new JobMetrics(registry, new JobHandlerRegistry(List.of(handler("demo.work"))));

    private static JobHandler handler(String type) {
        return new JobHandler() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public void handle(JobContext ctx) {
            }
        };
    }

    @Test
    void theScrapeUsesThePrdNamesAndTags() {
        metrics.attemptFinished("demo.work", JobAttemptOutcome.SUCCEEDED, Duration.ofMillis(300));
        metrics.attemptFinished("demo.work", JobAttemptOutcome.FAILED, Duration.ofSeconds(2));
        metrics.retryScheduled("demo.work");
        metrics.workerLost("demo.work");
        metrics.scheduleLag(Duration.ofMillis(700));

        String scrape = registry.scrape();

        assertThat(scrape)
                .contains("jobs_executed_total{outcome=\"SUCCEEDED\",type=\"demo.work\"} 1.0")
                .contains("jobs_executed_total{outcome=\"FAILED\",type=\"demo.work\"} 1.0")
                .contains("jobs_executed_total{outcome=\"WORKER_LOST\",type=\"demo.work\"} 1.0")
                .contains("jobs_retries_total{type=\"demo.work\"} 1.0")
                .contains("jobs_lease_expired_total 1.0")
                .contains("jobs_attempt_duration_seconds_count{type=\"demo.work\"} 2")
                // A histogram, so Grafana can compute p50/p95 over all workers with histogram_quantile.
                .contains("jobs_attempt_duration_seconds_bucket{type=\"demo.work\",le=\"0.5\"} 1")
                .contains("jobs_schedule_lag_seconds_count 1")
                .contains("jobs_schedule_lag_seconds_bucket{le=\"1.0\"} 1");
    }

    @Test
    void aWorkerLostAttemptHasNoDuration() {
        metrics.workerLost("demo.work");

        assertThat(registry.find(JobMetrics.ATTEMPT_DURATION).timer()).isNull();
    }

    @Test
    void anUnregisteredTypeIsTaggedUnknownSoTheTagValuesStayBounded() {
        for (int i = 0; i < 50; i++) {
            metrics.attemptFinished("made.up." + UUID.randomUUID(), JobAttemptOutcome.FAILED, Duration.ofMillis(1));
            metrics.retryScheduled(null);
        }

        assertThat(registry.find(JobMetrics.EXECUTED).counters()).hasSize(1);
        assertThat(registry.get(JobMetrics.EXECUTED).tag("type", "unknown").counter().count()).isEqualTo(50);
        assertThat(registry.get(JobMetrics.RETRIES).tag("type", "unknown").counter().count()).isEqualTo(50);
    }

    @Test
    void aNegativeLagFromClockSkewIsRecordedAsZero() {
        metrics.scheduleLag(Duration.ofSeconds(-3));

        assertThat(registry.get(JobMetrics.SCHEDULE_LAG).timer().max(java.util.concurrent.TimeUnit.SECONDS))
                .isZero();
        assertThat(registry.get(JobMetrics.SCHEDULE_LAG).timer().count()).isEqualTo(1);
    }

    @Test
    void onlyTheAllowedTagKeysAreUsed() {
        metrics.attemptFinished("demo.work", JobAttemptOutcome.TIMEOUT, Duration.ofSeconds(1));
        metrics.retryScheduled("demo.work");
        metrics.workerLost("demo.work");
        metrics.scheduleLag(Duration.ofSeconds(1));

        registry.getMeters().forEach(meter -> meter.getId().getTags()
                .forEach(tag -> assertThat(tag.getKey()).isIn("type", "outcome")));
    }
}
