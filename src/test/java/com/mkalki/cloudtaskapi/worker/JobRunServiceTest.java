package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.JobFailureService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JobRunServiceTest {

    @Test
    void anErrorOverFourKilobytesIsCutToFourKilobytes() {
        String longError = "x".repeat(JobFailureService.MAX_ERROR_CHARS + 500);

        assertThat(JobFailureService.truncate(longError)).hasSize(JobFailureService.MAX_ERROR_CHARS);
        assertThat(JobFailureService.MAX_ERROR_CHARS).isEqualTo(4096);
    }

    @Test
    void shortAndMissingErrorsAreKept() {
        assertThat(JobFailureService.truncate("boom")).isEqualTo("boom");
        assertThat(JobFailureService.truncate(null)).isNull();
    }
}
