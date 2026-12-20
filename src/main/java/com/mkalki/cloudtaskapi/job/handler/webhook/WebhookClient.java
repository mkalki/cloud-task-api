package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Sends one webhook call with SSRF protection.
 *
 * <ul>
 *   <li>Only http and https, no credentials in the URL, only allowlisted headers ({@link WebhookHeaders}).</li>
 *   <li>Every connection goes through {@link ValidatingDnsResolver}, so the address that was checked is the
 *       address that is used. This holds for the first request and for every redirect.</li>
 *   <li>Redirects are followed here, not by Apache: at most {@code maxRedirects}, and each target is checked
 *       again from the start (scheme, host, address).</li>
 *   <li>Connect, read and total timeouts. The response body is read only up to {@code maxResponseBytes}.</li>
 *   <li>No automatic retries (retries belong to the job system) and no proxy.</li>
 * </ul>
 *
 * <p>A blocked or invalid target throws {@link WebhookRejectedException}. Network trouble (timeout,
 * refused connection, unknown host) throws IOException. The caller decides what is retryable.
 *
 * <p>Java socket reads cannot be interrupted by Thread.interrupt, so a call that is cancelled stops at
 * the next read; the read timeout bounds that wait.
 */
public class WebhookClient implements AutoCloseable {

    static final String USER_AGENT = "CloudTask-Webhook/1.0";

    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    static final Set<String> METHODS_WITH_BODY = Set.of("POST", "PUT", "PATCH");
    private static final Set<Integer> REDIRECT_CODES = Set.of(301, 302, 303, 307, 308);
    private static final int READ_BUFFER_BYTES = 8192;

    private final CloseableHttpClient httpClient;
    private final long maxResponseBytes;
    private final int maxRedirects;
    private final long totalTimeoutNanos;
    private final AddressPolicy policy;

    public WebhookClient(WebhookProperties properties, AddressPolicy policy, HostResolver hostResolver) {
        this.policy = policy;
        this.maxResponseBytes = properties.maxResponseBytes();
        this.maxRedirects = properties.maxRedirects();
        this.totalTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(properties.totalTimeoutMs());

        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new ValidatingDnsResolver(hostResolver, policy))
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(properties.connectTimeoutMs()))
                        .setSocketTimeout(Timeout.ofMilliseconds(properties.readTimeoutMs()))
                        .build())
                .setMaxConnTotal(20)
                .setMaxConnPerRoute(5)
                .build();

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(properties.connectTimeoutMs()))
                .setResponseTimeout(Timeout.ofMilliseconds(properties.readTimeoutMs()))
                .setRedirectsEnabled(false)
                .build();

        // No useSystemProperties() and no proxy: nothing may route the call around the resolver.
        this.httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .setUserAgent(USER_AGENT)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableContentCompression()
                .build();
    }

    /**
     * @param cancelled checked before each request and while the body is read; true aborts with IOException
     * @throws WebhookRejectedException the request is not allowed (retrying cannot help)
     * @throws IOException              network failure, timeout, or the call was cancelled
     */
    public WebhookResponse send(WebhookRequest request, BooleanSupplier cancelled) throws IOException {
        String method = request.method();
        if (!METHODS.contains(method)) {
            throw rejected("HTTP method is not allowed");
        }
        String body = request.body();
        if (body != null && !METHODS_WITH_BODY.contains(method)) {
            throw rejected("A body needs POST, PUT or PATCH");
        }

        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> header : request.headers().entrySet()) {
            try {
                WebhookHeaders.check(header.getKey(), header.getValue());
            } catch (IllegalArgumentException e) {
                throw rejected(e.getMessage());
            }
            headers.put(header.getKey(), header.getValue());
        }

        URI current = withoutFragment(request.uri());
        long deadline = System.nanoTime() + totalTimeoutNanos;

        for (int hop = 0; ; hop++) {
            checkTarget(current);
            failIfStopped(cancelled, deadline);

            HttpUriRequestBase httpRequest = build(method, current, headers, body);
            CloseableHttpResponse response = null;
            boolean dropped = false;
            try {
                response = httpClient.execute(httpRequest);
                int code = response.getCode();

                if (!REDIRECT_CODES.contains(code)) {
                    BodyRead read = readBody(response.getEntity(), deadline, cancelled);
                    if (read.truncated()) {
                        // Drop the connection now. A normal close would try to read the rest of the body,
                        // and a second close after this one would fail on the closed socket.
                        response.close(CloseMode.IMMEDIATE);
                        dropped = true;
                    }
                    return new WebhookResponse(code, read.truncated(), read.bytes(), hop);
                }

                Header location = response.getFirstHeader("Location");
                if (location == null || location.getValue() == null || location.getValue().isBlank()) {
                    return new WebhookResponse(code, false, 0, hop);
                }
                if (hop >= maxRedirects) {
                    throw rejected("Too many redirects");
                }

                URI next = redirectTarget(current, location.getValue());
                if (code == 303 && !method.equals("HEAD")
                        || (code == 301 || code == 302) && method.equals("POST")) {
                    method = "GET";
                    body = null;
                }
                if (!sameOrigin(current, next)) {
                    headers = onlyHarmlessHeaders(headers);
                }
                if (body == null) {
                    headers.remove("Content-Type");
                }
                current = next;
            } catch (IOException e) {
                throw translate(e);
            } finally {
                if (response != null && !dropped) {
                    closeQuietly(response);
                }
            }
        }
    }

    /** The result is already decided when this runs, so a failure to close must not replace it. */
    private static void closeQuietly(CloseableHttpResponse response) {
        try {
            response.close();
        } catch (IOException e) {
            response.close(CloseMode.IMMEDIATE);
        }
    }

    @Override
    public void close() throws IOException {
        httpClient.close();
    }

    private static HttpUriRequestBase build(String method, URI uri, Map<String, String> headers, String body) {
        HttpUriRequestBase request = new HttpUriRequestBase(method, uri);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            request.addHeader(header.getKey(), header.getValue());
        }
        if (body != null) {
            request.setEntity(new StringEntity(body, StandardCharsets.UTF_8));
        }
        return request;
    }

    /**
     * Scheme, credentials and host are checked here, and an IP address written into the URL is checked
     * right away. Host names are checked by the DNS resolver, which Apache calls before every connect.
     */
    private void checkTarget(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw rejected("Only http and https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) {
            throw rejected("URLs with credentials are not allowed");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw rejected("URL has no valid host");
        }
        if (policy.isBlockedLiteral(uri.getHost())) {
            throw rejected("Target address is not allowed");
        }
    }

    private static URI redirectTarget(URI current, String location) {
        try {
            return withoutFragment(current.resolve(location.trim()));
        } catch (IllegalArgumentException e) {
            throw rejected("Redirect location is invalid");
        }
    }

    private static URI withoutFragment(URI uri) {
        String text = uri.toString();
        int hash = text.indexOf('#');
        if (hash < 0) {
            return uri;
        }
        try {
            return new URI(text.substring(0, hash));
        } catch (URISyntaxException e) {
            throw rejected("URL is invalid");
        }
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return uri.getScheme().equalsIgnoreCase("https") ? 443 : 80;
    }

    /** After a redirect to another origin, credentials and tokens must not follow. */
    private static Map<String, String> onlyHarmlessHeaders(Map<String, String> headers) {
        Map<String, String> kept = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (name.equals("accept") || name.equals("user-agent") || name.equals("content-type")) {
                kept.put(header.getKey(), header.getValue());
            }
        }
        return kept;
    }

    private void failIfStopped(BooleanSupplier cancelled, long deadline) throws IOException {
        if (cancelled.getAsBoolean()) {
            throw new IOException("Webhook call was cancelled");
        }
        if (System.nanoTime() - deadline > 0) {
            throw new IOException("Webhook call exceeded the total time limit");
        }
    }

    /**
     * Reads at most maxResponseBytes + 1 bytes. The stream is not closed here: closing it would read the
     * rest of the body. The response is closed by the caller's try block, which drops the connection.
     */
    private BodyRead readBody(HttpEntity entity, long deadline, BooleanSupplier cancelled) throws IOException {
        if (entity == null) {
            return new BodyRead(0, false);
        }
        if (entity.getContentLength() > maxResponseBytes) {
            return new BodyRead(0, true);
        }
        InputStream in = entity.getContent();
        if (in == null) {
            return new BodyRead(0, false);
        }

        byte[] buffer = new byte[READ_BUFFER_BYTES];
        long total = 0;
        while (true) {
            failIfStopped(cancelled, deadline);
            int wanted = (int) Math.min(buffer.length, maxResponseBytes - total + 1);
            int read = in.read(buffer, 0, wanted);
            if (read < 0) {
                return new BodyRead(total, false);
            }
            total += read;
            if (total > maxResponseBytes) {
                return new BodyRead(total, true);
            }
        }
    }

    /** A blocked address surfaces as an IOException from deep inside Apache; find it and rethrow as a rejection. */
    private static IOException translate(IOException e) {
        Throwable cause = e;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof BlockedAddressException) {
                throw rejected("Target address is not allowed");
            }
            cause = cause.getCause();
        }
        return e;
    }

    private static WebhookRejectedException rejected(String message) {
        return new WebhookRejectedException(message);
    }

    private record BodyRead(long bytes, boolean truncated) {
    }
}
