package com.mkalki.cloudtaskapi.metrics;

import com.mkalki.cloudtaskapi.job.JobRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.queue.QueueDepths;
import com.mkalki.cloudtaskapi.queue.QueueService;
import com.mkalki.cloudtaskapi.worker.WorkerHeartbeats;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Gauges for the state of the whole system (PRD FR-7.1): queue depths (ZCARD of the three Redis queues), the number
 * of DEAD jobs (a count in PostgreSQL) and the live workers (heartbeat keys).
 *
 * <p>These numbers are the same whichever process reads them, so only the scheduler role registers them. Otherwise
 * every worker would report the same queue depth and a Grafana {@code sum} would multiply it. With several scheduler
 * instances the dashboard uses {@code max}.
 *
 * <p>Each value is cached for {@code cloudtask.metrics.gauge-cache-ttl} (see {@link CachedReading}).
 */
@Component
@Profile("scheduler")
public class JobGauges {

    static final String QUEUE_DEPTH = "jobs.queue.depth";
    static final String DEAD = "jobs.dead";
    static final String WORKERS_ACTIVE = "workers.active";

    private final CachedReading<QueueDepths> depths;
    private final CachedReading<Long> dead;
    private final CachedReading<Integer> workers;

    public JobGauges(
            MeterRegistry registry,
            QueueService queueService,
            JobRepository jobRepository,
            WorkerHeartbeats heartbeats,
            MetricsProperties properties,
            Clock clock
    ) {
        this.depths = new CachedReading<>("queue depths", queueService::depths, properties.gaugeCacheTtl(), clock);
        this.dead = new CachedReading<>(
                "DEAD job count", () -> jobRepository.countByStatus(JobStatus.DEAD), properties.gaugeCacheTtl(), clock);
        this.workers = new CachedReading<>(
                "live workers", () -> heartbeats.listLive().size(), properties.gaugeCacheTtl(), clock);

        queueDepth(registry, "scheduled", QueueDepths::scheduled);
        queueDepth(registry, "ready", QueueDepths::ready);
        queueDepth(registry, "processing", QueueDepths::processing);

        // strongReference: by default a gauge holds its object weakly and reports NaN once it is garbage collected.
        Gauge.builder(DEAD, dead, reading -> toDouble(reading.get()))
                .description("Jobs in status DEAD (the dead-letter queue), counted in PostgreSQL")
                .strongReference(true)
                .register(registry);
        Gauge.builder(WORKERS_ACTIVE, workers, reading -> toDouble(reading.get()))
                .description("Workers whose heartbeat key exists in Redis")
                .strongReference(true)
                .register(registry);
    }

    private void queueDepth(MeterRegistry registry, String queue, ToLongFunction<QueueDepths> size) {
        Gauge.builder(QUEUE_DEPTH, depths, reading -> reading.get()
                        .map(d -> (double) size.applyAsLong(d))
                        .orElse(Double.NaN))
                .description("Entries in a Redis job queue (an accelerator: PostgreSQL holds the truth)")
                .tag("queue", queue)
                .strongReference(true)
                .register(registry);
    }

    private static double toDouble(Optional<? extends Number> value) {
        return value.map(Number::doubleValue).orElse(Double.NaN);
    }
}
