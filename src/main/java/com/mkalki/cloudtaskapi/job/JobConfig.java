package com.mkalki.cloudtaskapi.job;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Random;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({JobProperties.class, RetryProperties.class})
public class JobConfig {

    @Bean
    RetryPolicy retryPolicy(RetryProperties properties) {
        return new RetryPolicy(properties.baseDelay(), properties.maxDelay(), new Random());
    }
}
