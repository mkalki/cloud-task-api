package com.mkalki.cloudtaskapi.job;

import java.time.Duration;
import java.util.Random;

/**
 * How long a failed job waits before its next attempt: exponential backoff with full jitter.
 *
 * <p>The ceiling grows as {@code min(maxDelay, baseDelay * 2^(failedAttempt - 1))}. The delay is a random
 * value between 0 and that ceiling, so jobs that failed together do not all come back together.
 * Pure logic: the random source is passed in, so tests can fix it.
 */
public class RetryPolicy {

    /** 2^30 already exceeds any sensible cap, and a larger shift could overflow a long. */
    private static final int MAX_SHIFT = 30;

    private final Duration baseDelay;
    private final Duration maxDelay;
    private final Random random;

    public RetryPolicy(Duration baseDelay, Duration maxDelay, Random random) {
        if (baseDelay.toMillis() < 1) {
            throw new IllegalArgumentException("baseDelay must be at least 1 millisecond");
        }
        if (maxDelay.compareTo(baseDelay) < 0) {
            throw new IllegalArgumentException("maxDelay cannot be shorter than baseDelay");
        }
        this.baseDelay = baseDelay;
        this.maxDelay = maxDelay;
        this.random = random;
    }

    /** The longest possible wait after the given failed attempt (1 for the first failure). */
    public Duration ceiling(int failedAttempt) {
        if (failedAttempt < 1) {
            throw new IllegalArgumentException("failedAttempt starts at 1");
        }
        int shift = Math.min(failedAttempt - 1, MAX_SHIFT);
        long baseMs = baseDelay.toMillis();
        long maxMs = maxDelay.toMillis();
        // baseMs * 2^shift > maxMs is the same as baseMs > maxMs / 2^shift. Comparing this way never overflows.
        if (baseMs > (maxMs >> shift)) {
            return maxDelay;
        }
        return Duration.ofMillis(baseMs << shift);
    }

    /** A random wait from zero up to {@link #ceiling}, both included. */
    public Duration delay(int failedAttempt) {
        long ceilingMs = ceiling(failedAttempt).toMillis();
        return Duration.ofMillis(random.nextLong(ceilingMs + 1));
    }
}
