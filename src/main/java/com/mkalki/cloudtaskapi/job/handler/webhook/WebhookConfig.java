package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the webhook client. The address policy is strict unless the test-only switch is on. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WebhookProperties.class)
public class WebhookConfig {

    private static final Logger log = LoggerFactory.getLogger(WebhookConfig.class);

    @Bean
    AddressPolicy addressPolicy(WebhookProperties properties) {
        if (properties.allowLoopback()) {
            log.warn("cloudtask.webhook.allow-loopback is true: webhooks may call 127.0.0.0/8 and ::1. Tests only.");
        }
        return new AddressPolicy(properties.allowLoopback());
    }

    @Bean
    WebhookClient webhookClient(WebhookProperties properties, AddressPolicy policy) {
        return new WebhookClient(properties, policy, HostResolver.SYSTEM);
    }
}
