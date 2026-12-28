package com.mkalki.cloudtaskapi.worker;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Adds the test.controlled job type and an e-mail sender that records what the digest handler sends.
 * They are beans here, not components, so other tests never see them.
 */
@TestConfiguration(proxyBeanMethods = false)
public class WorkerTestConfig {

    @Bean
    ControlledHandler controlledHandler() {
        return new ControlledHandler();
    }

    @Bean
    FlakyHandler flakyHandler() {
        return new FlakyHandler();
    }

    @Bean
    MdcRecordingHandler mdcRecordingHandler() {
        return new MdcRecordingHandler();
    }

    @Bean
    @Primary
    RecordingEmailSender recordingEmailSender() {
        return new RecordingEmailSender();
    }
}
