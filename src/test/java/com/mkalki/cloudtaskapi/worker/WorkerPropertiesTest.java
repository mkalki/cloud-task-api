package com.mkalki.cloudtaskapi.worker;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerPropertiesTest {

    private static WorkerProperties of(int concurrency, long leaseMs, long pollMin, long pollMax) {
        return new WorkerProperties(true, concurrency, leaseMs, pollMin, pollMax,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(15));
    }

    @Test
    void leaseIsRenewedThreeTimesPerLeasePeriod() {
        assertThat(of(4, 30_000, 200, 1000).renewIntervalMs()).isEqualTo(10_000);
        assertThat(of(1, 600, 20, 100).renewIntervalMs()).isEqualTo(200);
    }

    @Test
    void concurrencyBelowOneIsRejected() {
        assertThatThrownBy(() -> of(0, 30_000, 200, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("concurrency");
    }

    @Test
    void aTooShortLeaseIsRejected() {
        assertThatThrownBy(() -> of(4, 99, 200, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lease-ms");
    }

    @Test
    void pollMaxBelowPollMinIsRejected() {
        assertThatThrownBy(() -> of(4, 30_000, 500, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("poll");
    }

    @Test
    void aNegativeShutdownGraceIsRejected() {
        assertThatThrownBy(() -> new WorkerProperties(true, 4, 30_000, 200, 1000,
                Duration.ofSeconds(-1), Duration.ofSeconds(5), Duration.ofSeconds(15)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shutdown-grace");
    }

    @Test
    void aHeartbeatTtlThatIsNotLongerThanTheIntervalIsRejected() {
        assertThatThrownBy(() -> new WorkerProperties(true, 4, 30_000, 200, 1000,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("heartbeat-ttl");
    }

    @Test
    void theDefaultsMatchThePrd() {
        WorkerProperties defaults = new WorkerProperties(true, 4, 30_000, 200, 1000,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(15));
        assertThat(defaults.shutdownGrace()).hasSeconds(30);
        assertThat(defaults.heartbeatInterval()).hasSeconds(5);
        assertThat(defaults.heartbeatTtl()).hasSeconds(15);
    }
}
