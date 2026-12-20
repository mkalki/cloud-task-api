package com.mkalki.cloudtaskapi.job;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPolicyTest {

    private static final Duration BASE = Duration.ofSeconds(2);
    private static final Duration CAP = Duration.ofMinutes(5);

    /** Always draws the highest value the bound allows. */
    private static final Random HIGHEST = new Random() {
        @Override
        public long nextLong(long bound) {
            return bound - 1;
        }
    };

    /** Always draws zero. */
    private static final Random LOWEST = new Random() {
        @Override
        public long nextLong(long bound) {
            return 0;
        }
    };

    @Test
    void theCeilingDoublesWithEveryFailedAttempt() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random());

        assertThat(policy.ceiling(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy.ceiling(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(policy.ceiling(3)).isEqualTo(Duration.ofSeconds(8));
        assertThat(policy.ceiling(4)).isEqualTo(Duration.ofSeconds(16));
        assertThat(policy.ceiling(8)).isEqualTo(Duration.ofSeconds(256));
    }

    @Test
    void theCeilingStopsAtTheCap() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random());

        assertThat(policy.ceiling(9)).isEqualTo(CAP);
        assertThat(policy.ceiling(10)).isEqualTo(CAP);
        assertThat(policy.ceiling(31)).isEqualTo(CAP);
    }

    @Test
    void aHugeAttemptNumberDoesNotOverflow() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random());

        assertThat(policy.ceiling(1_000)).isEqualTo(CAP);
        assertThat(policy.ceiling(Integer.MAX_VALUE)).isEqualTo(CAP);
        assertThat(new RetryPolicy(Duration.ofDays(30), Duration.ofDays(365), new Random())
                .ceiling(Integer.MAX_VALUE)).isEqualTo(Duration.ofDays(365));
    }

    @Test
    void aBaseDelayAboveTheCapIsRejectedAndAnEqualCapIsAccepted() {
        assertThatThrownBy(() -> new RetryPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5), new Random()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new RetryPolicy(Duration.ofSeconds(5), Duration.ofSeconds(5), new Random()).ceiling(4))
                .isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void theDelayIsRandomBetweenZeroAndTheCeilingBothIncluded() {
        assertThat(new RetryPolicy(BASE, CAP, LOWEST).delay(3)).isEqualTo(Duration.ZERO);
        assertThat(new RetryPolicy(BASE, CAP, HIGHEST).delay(3)).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void thousandsOfDrawsStayInsideTheBoundsAndAreNotAllEqual() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random(42));

        for (int attempt = 1; attempt <= 12; attempt++) {
            long ceilingMs = policy.ceiling(attempt).toMillis();
            long smallest = Long.MAX_VALUE;
            long largest = Long.MIN_VALUE;
            for (int i = 0; i < 2_000; i++) {
                long delayMs = policy.delay(attempt).toMillis();
                assertThat(delayMs).isBetween(0L, ceilingMs);
                smallest = Math.min(smallest, delayMs);
                largest = Math.max(largest, delayMs);
            }
            assertThat(largest).as("jitter spreads the delays, attempt " + attempt).isGreaterThan(smallest);
        }
    }

    @Test
    void theFirstFailureNeverWaitsLongerThanTheBaseDelay() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random(7));

        for (int i = 0; i < 2_000; i++) {
            assertThat(policy.delay(1)).isLessThanOrEqualTo(BASE);
        }
    }

    @Test
    void anAttemptNumberBelowOneIsRejected() {
        RetryPolicy policy = new RetryPolicy(BASE, CAP, new Random());

        assertThatThrownBy(() -> policy.ceiling(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.delay(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theRetrySettingsAreValidated() {
        assertThatThrownBy(() -> new RetryProperties(Duration.ZERO, CAP))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryProperties(BASE, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new RetryProperties(BASE, CAP).maxDelay()).isEqualTo(CAP);
    }
}
