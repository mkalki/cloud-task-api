package com.mkalki.cloudtaskapi.realtime;

import java.time.Duration;
import java.util.List;

/** The production defaults of cloudtask.realtime.*, with a few values a test can change. */
final class RealtimeTestProperties {

    private RealtimeTestProperties() {
    }

    static RealtimeProperties defaults() {
        return with(Duration.ofSeconds(10), 100);
    }

    static RealtimeProperties with(Duration connectTimeout, int maxPendingSessions) {
        return new RealtimeProperties(List.of(), connectTimeout, maxPendingSessions, Duration.ofSeconds(5),
                Duration.ofSeconds(10), 8192, 262_144, Duration.ofSeconds(10));
    }
}
