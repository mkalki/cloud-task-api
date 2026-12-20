package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code cloudtask.webhook.*}.
 *
 * @param allowLoopback    TESTS ONLY. Lets the webhook client call 127.0.0.0/8 and ::1 so a local test
 *                         server can be used. Every other private range stays blocked. Default false
 * @param connectTimeoutMs longest wait to open a connection
 * @param readTimeoutMs    longest wait for the next bytes of a response
 * @param totalTimeoutMs   longest time for one call, redirects included
 * @param maxResponseBytes bytes of a response body that are read before the connection is dropped
 * @param maxRedirects     redirects followed, each one validated again
 */
@ConfigurationProperties(prefix = "cloudtask.webhook")
public record WebhookProperties(
        @DefaultValue("false") boolean allowLoopback,
        @DefaultValue("5000") long connectTimeoutMs,
        @DefaultValue("10000") long readTimeoutMs,
        @DefaultValue("30000") long totalTimeoutMs,
        @DefaultValue("1048576") long maxResponseBytes,
        @DefaultValue("3") int maxRedirects
) {

    public WebhookProperties {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1 || totalTimeoutMs < 1) {
            throw new IllegalArgumentException("cloudtask.webhook timeouts must be at least 1 ms");
        }
        if (maxResponseBytes < 1) {
            throw new IllegalArgumentException("cloudtask.webhook.max-response-bytes must be at least 1");
        }
        if (maxRedirects < 0 || maxRedirects > 10) {
            throw new IllegalArgumentException("cloudtask.webhook.max-redirects must be between 0 and 10");
        }
    }
}
