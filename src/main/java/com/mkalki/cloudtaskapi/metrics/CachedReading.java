package com.mkalki.cloudtaskapi.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * A value read from Redis or PostgreSQL at most once per {@code ttl}. Gauges call {@link #get()} on every scrape;
 * with several scrapers (or a short scrape interval) this keeps the reads bounded.
 *
 * <p>A scrape never waits longer than {@code readTimeout} for a reading. The read runs on this reading's own thread:
 * when it is slower than {@code readTimeout} (PostgreSQL down: Hikari waits 30 s for a connection), the scrape
 * reports NaN and goes on, and the read finishes in the background. While it runs, no second read starts.
 * Without this limit one slow read would make the whole scrape time out, and Prometheus would lose every metric of
 * the process (HTTP, JVM, connection pool) exactly when they are needed.
 *
 * <p>A failed or timed-out read reports "no value", so the gauge shows NaN and the Grafana panel a gap instead of
 * a stale number. A failed read is cached for the ttl like a good one.
 */
final class CachedReading<T> implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CachedReading.class);

    private final String name;
    private final Supplier<T> source;
    private final Duration ttl;
    private final Duration readTimeout;
    private final Clock clock;
    private final ExecutorService reader;

    private T value;
    private Instant readAt;
    /** The read in progress, or null. Only one read runs at a time. */
    private Future<T> inFlight;

    CachedReading(String name, Supplier<T> source, Duration ttl, Duration readTimeout, Clock clock) {
        this.name = name;
        this.source = source;
        this.ttl = ttl;
        this.readTimeout = readTimeout;
        this.clock = clock;
        this.reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "metrics-" + name.replace(' ', '-'));
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * The cached value, read again once it is older than the ttl. Empty when the last read failed or is still
     * running after {@code readTimeout}.
     */
    synchronized Optional<T> get() {
        if (inFlight != null) {
            // A read started by an earlier call that was too slow. Take its result if it is there; never wait again.
            if (!inFlight.isDone()) {
                return Optional.empty();
            }
            collect(0);
        }
        Instant now = clock.instant();
        if (readAt == null || !now.isBefore(readAt.plus(ttl))) {
            readAt = now;
            inFlight = reader.submit(source::get);
            collect(readTimeout.toMillis());
        }
        return Optional.ofNullable(value);
    }

    /** Waits up to {@code waitMs} for the read in flight and stores its result, or "no value". */
    private void collect(long waitMs) {
        try {
            value = inFlight.get(waitMs, TimeUnit.MILLISECONDS);
            inFlight = null;
        } catch (TimeoutException e) {
            // inFlight stays set: the next call takes the result if it has arrived by then.
            value = null;
            log.warn("reading {} for metrics took longer than {} ms, reporting no value", name, waitMs);
        } catch (ExecutionException e) {
            inFlight = null;
            value = null;
            log.warn("could not read {} for metrics, reporting no value: {}", name, e.getCause().toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            value = null;
        }
    }

    /** Stops the reader thread (a read in progress is interrupted). */
    @Override
    public void close() {
        reader.shutdownNow();
    }
}
