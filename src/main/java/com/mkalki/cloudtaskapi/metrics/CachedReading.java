package com.mkalki.cloudtaskapi.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A value read from Redis or PostgreSQL at most once per {@code ttl}. Gauges call {@link #get()} on every scrape;
 * with several scrapers (or a short scrape interval) this keeps the reads bounded.
 *
 * <p>A failed read is cached as "no value" for the same ttl, so a Redis outage costs one timed-out read per ttl, not
 * one per scrape. The gauge then reports NaN, and the Grafana panel shows a gap instead of a stale number.
 */
final class CachedReading<T> {

    private static final Logger log = LoggerFactory.getLogger(CachedReading.class);

    private final String name;
    private final Supplier<T> source;
    private final Duration ttl;
    private final Clock clock;

    private T value;
    private Instant readAt;

    CachedReading(String name, Supplier<T> source, Duration ttl, Clock clock) {
        this.name = name;
        this.source = source;
        this.ttl = ttl;
        this.clock = clock;
    }

    /** The cached value, read again once it is older than the ttl. Empty when the last read failed. */
    synchronized Optional<T> get() {
        Instant now = clock.instant();
        if (readAt == null || !now.isBefore(readAt.plus(ttl))) {
            readAt = now;
            try {
                value = source.get();
            } catch (RuntimeException e) {
                value = null;
                log.warn("could not read {} for metrics, reporting no value: {}", name, e.toString());
            }
        }
        return Optional.ofNullable(value);
    }
}
