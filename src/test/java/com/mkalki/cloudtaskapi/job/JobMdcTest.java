package com.mkalki.cloudtaskapi.job;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JobMdcTest {

    @AfterEach
    void clear() {
        MDC.clear();
    }

    @Test
    void theKeysAreSetInsideTheBlockAndRemovedAfterIt() {
        UUID id = UUID.randomUUID();

        try (JobMdc ignored = JobMdc.put(id, 2, "w1")) {
            assertThat(MDC.get("jobId")).isEqualTo(id.toString());
            assertThat(MDC.get("attempt")).isEqualTo("2");
            assertThat(MDC.get("workerId")).isEqualTo("w1");
        }

        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    void aNestedBlockPutsBackWhatTheOuterBlockHad() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        try (JobMdc outer = JobMdc.put(first, 1, "w1")) {
            try (JobMdc inner = JobMdc.put(second, null, null)) {
                assertThat(MDC.get("jobId")).isEqualTo(second.toString());
                assertThat(MDC.get("workerId")).as("a null argument leaves the key alone").isEqualTo("w1");
            }
            assertThat(MDC.get("jobId")).isEqualTo(first.toString());
            assertThat(MDC.get("attempt")).isEqualTo("1");
        }
    }

    @Test
    void aWorkerIdSetForTheWholeThreadSurvivesAJobBlock() {
        MDC.put("workerId", "w1");

        try (JobMdc ignored = JobMdc.put(UUID.randomUUID(), 3, "w1")) {
            assertThat(MDC.get("attempt")).isEqualTo("3");
        }

        assertThat(MDC.get("workerId")).isEqualTo("w1");
        assertThat(MDC.get("jobId")).isNull();
        assertThat(MDC.get("attempt")).isNull();
    }
}
