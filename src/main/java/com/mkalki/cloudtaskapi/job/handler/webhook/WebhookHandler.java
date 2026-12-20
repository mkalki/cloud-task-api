package com.mkalki.cloudtaskapi.job.handler.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandler;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Calls a URL for the job owner. The payload:
 * <ul>
 *   <li>{@code url} (required): http or https, no credentials, no private or loopback IP address</li>
 *   <li>{@code method}: GET, POST, PUT, PATCH or DELETE (default POST)</li>
 *   <li>{@code headers}: an object of allowlisted headers, see {@link WebhookHeaders}</li>
 *   <li>{@code body}: text, or any JSON value that is sent as JSON text. Only with POST, PUT or PATCH</li>
 * </ul>
 * The same checks run at submit time (answer 400) and again when the job runs. Host names cannot be
 * judged at submit time because their DNS answer can change, so the real address check happens at connect
 * time inside {@link WebhookClient}.
 *
 * <p>Result mapping: 2xx succeeds. 408, 429 and 5xx fail in a way a retry can fix (an ordinary exception).
 * Other statuses, and a request that was refused, are {@link PermanentJobFailure}. A network failure
 * (timeout, refused connection) is retryable.
 *
 * <p>Delivery is at-least-once, so the receiver may see the same call twice after a crash. Send an
 * {@code X-Request-Id} header and let the receiver ignore repeats.
 *
 * <p>Neither the URL nor headers nor body are ever logged or put in an error message, because they can
 * carry tokens and personal data.
 */
@Component
public class WebhookHandler implements JobHandler {

    public static final String TYPE = "http.webhook";
    public static final int MAX_URL_LENGTH = 2048;

    private static final Logger log = LoggerFactory.getLogger(WebhookHandler.class);

    private static final Set<String> FIELDS = Set.of("url", "method", "headers", "body");
    private static final String DEFAULT_METHOD = "POST";

    private final WebhookClient client;
    private final AddressPolicy policy;

    public WebhookHandler(WebhookClient client, AddressPolicy policy) {
        this.client = client;
        this.policy = policy;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validatePayload(JsonNode payload) {
        parse(payload);
    }

    @Override
    public void handle(JobContext ctx) {
        WebhookRequest request;
        try {
            request = parse(ctx.payload());
        } catch (InvalidJobRequestException e) {
            throw new PermanentJobFailure(e.getMessage());
        }

        WebhookResponse response;
        try {
            response = client.send(request, ctx::isCancelled);
        } catch (WebhookRejectedException e) {
            throw new PermanentJobFailure("http.webhook refused the request: " + e.getMessage());
        } catch (IOException e) {
            // Only the exception type, never its message: it can contain the host or the URL.
            throw new IllegalStateException("http.webhook call failed: " + e.getClass().getSimpleName());
        }

        log.info("webhook finished jobId={} type={} attempt={} status={} redirects={} bodyTruncated={}",
                ctx.jobId(), ctx.type(), ctx.attempt(), response.status(), response.redirects(),
                response.bodyTruncated());
        checkStatus(response.status());
    }

    /** 2xx is success, 408/429/5xx can succeed on a retry, everything else cannot. */
    static void checkStatus(int status) {
        if (status >= 200 && status < 300) {
            return;
        }
        if (status == 408 || status == 429 || status >= 500) {
            throw new IllegalStateException("http.webhook got HTTP " + status + " (retryable)");
        }
        throw new PermanentJobFailure("http.webhook got HTTP " + status + " (not retryable)");
    }

    private WebhookRequest parse(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            throw invalid("payload must be a JSON object");
        }
        for (Iterator<String> names = payload.fieldNames(); names.hasNext(); ) {
            if (!FIELDS.contains(names.next())) {
                throw invalid("payload has an unknown field. Allowed fields: " + sorted(FIELDS));
            }
        }

        URI uri = parseUrl(payload.get("url"));
        String method = parseMethod(payload.get("method"));
        Map<String, String> headers = parseHeaders(payload.get("headers"));
        String body = parseBody(payload.get("body"), method, headers);
        return new WebhookRequest(uri, method, headers, body);
    }

    private URI parseUrl(JsonNode node) {
        if (!present(node) || !node.isTextual() || node.asText().isBlank()) {
            throw invalid("url is required and must be text");
        }
        String text = node.asText().trim();
        if (text.length() > MAX_URL_LENGTH) {
            throw invalid("url must be at most " + MAX_URL_LENGTH + " characters");
        }

        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            throw invalid("url is not a valid URL");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw invalid("url must start with http:// or https://");
        }
        if (uri.getRawUserInfo() != null) {
            throw invalid("url must not contain a user name or password");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw invalid("url must contain a valid host");
        }
        if (policy.isBlockedLiteral(uri.getHost())) {
            throw invalid("url points to an address that is not allowed");
        }
        return uri;
    }

    private String parseMethod(JsonNode node) {
        if (!present(node)) {
            return DEFAULT_METHOD;
        }
        String method = node.isTextual() ? node.asText().trim().toUpperCase(Locale.ROOT) : "";
        if (!WebhookClient.METHODS.contains(method)) {
            throw invalid("method must be one of " + sorted(WebhookClient.METHODS));
        }
        return method;
    }

    private Map<String, String> parseHeaders(JsonNode node) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (!present(node)) {
            return headers;
        }
        if (!node.isObject()) {
            throw invalid("headers must be a JSON object");
        }
        if (node.size() > WebhookHeaders.MAX_HEADERS) {
            throw invalid("headers can have at most " + WebhookHeaders.MAX_HEADERS + " entries");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (!entry.getValue().isTextual()) {
                throw invalid("header values must be text");
            }
            try {
                WebhookHeaders.check(entry.getKey(), entry.getValue().asText());
            } catch (IllegalArgumentException e) {
                throw invalid(e.getMessage());
            }
            if (headers.put(entry.getKey(), entry.getValue().asText()) != null) {
                throw invalid("a header is listed twice");
            }
        }
        return headers;
    }

    private String parseBody(JsonNode node, String method, Map<String, String> headers) {
        if (!present(node)) {
            return null;
        }
        if (!WebhookClient.METHODS_WITH_BODY.contains(method)) {
            throw invalid("a body needs method POST, PUT or PATCH");
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (!headers.containsKey("Content-Type")) {
            headers.put("Content-Type", "application/json");
        }
        return node.toString();
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isNull();
    }

    private static List<String> sorted(Set<String> values) {
        List<String> list = new ArrayList<>(values);
        list.sort(String::compareTo);
        return list;
    }

    /** The client's values are never echoed back, so the message cannot carry injected text. */
    private static InvalidJobRequestException invalid(String message) {
        return new InvalidJobRequestException("http.webhook " + message);
    }
}
