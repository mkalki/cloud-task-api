package com.mkalki.cloudtaskapi.job.handler.webhook;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * One webhook call. The text form leaves out the headers (they may carry credentials), the body and the
 * URL's path and query (they may carry tokens).
 */
public record WebhookRequest(URI uri, String method, Map<String, String> headers, String body) {

    public WebhookRequest {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(method, "method");
        method = method.toUpperCase(Locale.ROOT);
        headers = headers == null ? Map.of() : headers;
    }

    @Override
    public String toString() {
        return "WebhookRequest[method=" + method + ", host=" + uri.getHost() + "]";
    }
}
