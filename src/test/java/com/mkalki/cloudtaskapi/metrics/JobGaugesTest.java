package com.mkalki.cloudtaskapi.metrics;

import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.QueueDepths;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.scheduler.MutableClock;
import com.mkalki.cloudtaskapi.worker.WorkerHeartbeats;
import com.mkalki.cloudtaskapi.worker.WorkerStatus;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The gauges with Redis and PostgreSQL mocked: values, caching, and what happens when a read fails. */
class JobGaugesTest {

    private static final Instant START = Instant.parse("2027-01-11T10:00:00Z");

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final QueueService queue = mock(QueueService.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final WorkerHeartbeats heartbeats = mock(WorkerHeartbeats.class);
    private final MutableClock clock = new MutableClock(START);

    private void registerGauges() {
        new JobGauges(registry, queue, jobs, heartbeats, new MetricsProperties(Duration.ofSeconds(5)), clock);
    }

    private double depth(String queueName) {
        return registry.get(JobGauges.QUEUE_DEPTH).tag("queue", queueName).gauge().value();
    }

    private static WorkerStatus worker(String id) {
        return new WorkerStatus(id, START, 0, 4, START);
    }

    @Test
    void theScrapeUsesThePrdNames() {
        when(queue.depths()).thenReturn(new QueueDepths(3, 2, 1));
        when(jobs.countByStatus(JobStatus.DEAD)).thenReturn(7L);
        when(heartbeats.listLive()).thenReturn(List.of(worker("a"), worker("b")));
        registerGauges();

        String scrape = registry.scrape();

        assertThat(scrape)
                .contains("jobs_queue_depth{queue=\"scheduled\"} 3.0")
                .contains("jobs_queue_depth{queue=\"ready\"} 2.0")
                .contains("jobs_queue_depth{queue=\"processing\"} 1.0")
                // The Prometheus client strips _total from a gauge name (the suffix is reserved for counters).
                .contains("jobs_dead 7.0")
                .contains("workers_active 2.0");
    }

    @Test
    void readingsAreCachedForTheTtlAndReadAgainAfterIt() {
        when(queue.depths()).thenReturn(new QueueDepths(1, 1, 1), new QueueDepths(9, 9, 9));
        registerGauges();

        assertThat(depth("ready")).isEqualTo(1.0);
        assertThat(depth("scheduled")).isEqualTo(1.0);
        clock.advance(Duration.ofSeconds(4));
        assertThat(depth("processing")).isEqualTo(1.0);
        verify(queue, times(1)).depths();

        clock.advance(Duration.ofSeconds(1));
        assertThat(depth("ready")).isEqualTo(9.0);
        verify(queue, times(2)).depths();
    }

    @Test
    void aFailedReadReportsNaNAndIsNotRetriedOnEveryScrape() {
        when(queue.depths()).thenThrow(new RedisConnectionFailureException("redis down"));
        when(jobs.countByStatus(JobStatus.DEAD)).thenReturn(2L);
        registerGauges();

        assertThat(depth("ready")).isNaN();
        assertThat(depth("scheduled")).isNaN();
        verify(queue, times(1)).depths();
        // The DEAD count comes from PostgreSQL and is not affected by Redis being down.
        assertThat(registry.get(JobGauges.DEAD).gauge().value()).isEqualTo(2.0);
    }

    @Test
    void aValueComesBackOnceTheSourceRecovers() {
        when(queue.depths())
                .thenThrow(new RedisConnectionFailureException("redis down"))
                .thenReturn(new QueueDepths(0, 5, 0));
        registerGauges();

        assertThat(depth("ready")).isNaN();
        clock.advance(Duration.ofSeconds(5));
        assertThat(depth("ready")).isEqualTo(5.0);
    }
}
