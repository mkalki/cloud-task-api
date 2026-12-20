package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The client against real local servers: SSRF table, redirects, size cap, timeouts, DNS seam. */
class WebhookClientTest {

    private static final BooleanSupplier NOT_CANCELLED = () -> false;

    private final List<AutoCloseable> toClose = new ArrayList<>();

    @AfterEach
    void cleanUp() throws Exception {
        for (AutoCloseable closeable : toClose) {
            closeable.close();
        }
    }

    private LocalServer server() throws IOException {
        LocalServer server = new LocalServer().start();
        toClose.add(server);
        return server;
    }

    private WebhookClient client(WebhookProperties properties, AddressPolicy policy, HostResolver resolver) {
        WebhookClient client = new WebhookClient(properties, policy, resolver);
        toClose.add(client);
        return client;
    }

    private static WebhookProperties props(long readTimeoutMs, long maxResponseBytes, int maxRedirects) {
        return new WebhookProperties(true, 2_000, readTimeoutMs, 20_000, maxResponseBytes, maxRedirects);
    }

    /** Can reach 127.0.0.1 (test switch on), nothing else private. */
    private WebhookClient loopbackClient() {
        return client(props(2_000, 1_048_576, 3), new AddressPolicy(true), HostResolver.SYSTEM);
    }

    private WebhookClient strictClient() {
        return client(props(2_000, 1_048_576, 3), AddressPolicy.strict(), HostResolver.SYSTEM);
    }

    private static WebhookRequest get(String url) {
        return new WebhookRequest(URI.create(url), "GET", Map.of(), null);
    }

    private static WebhookRequest post(String url, String body) {
        return new WebhookRequest(URI.create(url), "POST", Map.of(), body);
    }

    // ---------- normal calls ----------

    @Test
    void aPostSendsMethodBodyAndAllowedHeaders() throws Exception {
        LocalServer server = server();
        server.respond("/ok", 200, "fine");
        WebhookRequest request = new WebhookRequest(URI.create(server.url("/ok")), "post",
                Map.of("Content-Type", "application/json", "X-Request-Id", "abc"), "{\"a\":1}");

        WebhookResponse response = loopbackClient().send(request, NOT_CANCELLED);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.redirects()).isZero();
        LocalServer.Seen seen = server.last();
        assertThat(seen.method()).isEqualTo("POST");
        assertThat(seen.body()).isEqualTo("{\"a\":1}");
        assertThat(seen.headers()).containsEntry("content-type", "application/json");
        assertThat(seen.headers()).containsEntry("x-request-id", "abc");
        assertThat(seen.headers().get("user-agent")).isEqualTo(WebhookClient.USER_AGENT);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 204, 400, 404, 408, 429, 500, 503})
    void statusCodesAreReturnedAsTheyAre(int code) throws Exception {
        LocalServer server = server();
        server.respond("/s", code, null);

        assertThat(loopbackClient().send(get(server.url("/s")), NOT_CANCELLED).status()).isEqualTo(code);
    }

    @Test
    void aRedirectWithoutLocationIsReturnedAsIs() throws Exception {
        LocalServer server = server();
        server.respond("/nolocation", 302, null);

        assertThat(loopbackClient().send(get(server.url("/nolocation")), NOT_CANCELLED).status()).isEqualTo(302);
    }

    // ---------- blocked targets ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:{port}/",
            "http://localhost:{port}/",
            "http://[::1]:{port}/",
            "http://[::ffff:127.0.0.1]:{port}/",
            "http://[::ffff:7f00:1]:{port}/",
            "http://2130706433:{port}/",
            "http://10.0.0.1/",
            "http://172.16.0.1/",
            "http://192.168.0.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.64.0.1/",
            "http://224.0.0.1/",
            "http://0.0.0.0/",
            "http://[fc00::1]/",
            "http://[fe80::1]/"
    })
    void privateAndLoopbackTargetsAreRefusedWithoutConnecting(String template) throws Exception {
        LocalServer server = server();
        server.respond("/", 200, "should never be reached");
        String url = template.replace("{port}", String.valueOf(server.port()));

        assertThatThrownBy(() -> strictClient().send(get(url), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);

        assertThat(server.seen()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "gopher://example.com/",
            "ftp://example.com/x",
            "jar:http://example.com/!/",
            "javascript:alert(1)",
            "http://user:pw@example.com/",
            "http:///nohost",
            "/relative/only"
    })
    void otherSchemesAndMalformedTargetsAreRefused(String url) {
        assertThatThrownBy(() -> strictClient().send(get(url), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);
    }

    // ---------- redirects ----------

    @Test
    void aRelativeRedirectIsFollowed() throws Exception {
        LocalServer server = server();
        server.redirect("/old", 302, "/new");
        server.respond("/new", 200, "x");

        WebhookResponse response = loopbackClient().send(get(server.url("/old")), NOT_CANCELLED);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.redirects()).isEqualTo(1);
        assertThat(server.hits("/new")).isEqualTo(1);
    }

    @Test
    void threeRedirectsAreFollowed() throws Exception {
        LocalServer server = server();
        server.redirect("/h0", 302, "/h1");
        server.redirect("/h1", 302, "/h2");
        server.redirect("/h2", 302, "/h3");
        server.respond("/h3", 200, "x");

        WebhookResponse response = loopbackClient().send(get(server.url("/h0")), NOT_CANCELLED);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.redirects()).isEqualTo(3);
    }

    @Test
    void aFourthRedirectIsRefusedAndNeverFollowed() throws Exception {
        LocalServer server = server();
        server.redirect("/h0", 302, "/h1");
        server.redirect("/h1", 302, "/h2");
        server.redirect("/h2", 302, "/h3");
        server.redirect("/h3", 302, "/h4");
        server.respond("/h4", 200, "x");

        assertThatThrownBy(() -> loopbackClient().send(get(server.url("/h0")), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class)
                .hasMessageContaining("Too many redirects");

        assertThat(server.hits("/h4")).isZero();
    }

    @Test
    void aRedirectLoopEndsAtTheLimit() throws Exception {
        LocalServer server = server();
        server.redirect("/loop", 302, "/loop");

        assertThatThrownBy(() -> loopbackClient().send(get(server.url("/loop")), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class)
                .hasMessageContaining("Too many redirects");

        assertThat(server.hits("/loop")).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://10.0.0.1/x",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.64.0.1/",
            "http://0.0.0.0/",
            "http://[::ffff:10.0.0.1]/",
            "http://[fd00::1]/",
            "http://[fe80::1]/",
            "file:///etc/passwd",
            "gopher://127.0.0.1:70/_x",
            "ftp://example.com/",
            "http://user:pw@example.com/"
    })
    void everyRedirectHopIsCheckedAgain(String location) throws Exception {
        LocalServer server = server();
        server.redirect("/start", 302, location);

        // The client may call loopback (the test server), yet the redirect target is still refused.
        assertThatThrownBy(() -> loopbackClient().send(get(server.url("/start")), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);

        assertThat(server.hits("/start")).isEqualTo(1);
    }

    @Test
    void a302OnAPostBecomesAGetWithoutBodyAndA307KeepsThePost() throws Exception {
        LocalServer server = server();
        server.redirect("/p302", 302, "/t302");
        server.respond("/t302", 200, "x");
        server.redirect("/p307", 307, "/t307");
        server.respond("/t307", 200, "x");

        loopbackClient().send(post(server.url("/p302"), "data"), NOT_CANCELLED);
        LocalServer.Seen after302 = server.last();
        loopbackClient().send(post(server.url("/p307"), "data"), NOT_CANCELLED);
        LocalServer.Seen after307 = server.last();

        assertThat(after302.path()).isEqualTo("/t302");
        assertThat(after302.method()).isEqualTo("GET");
        assertThat(after302.body()).isEmpty();
        assertThat(after307.path()).isEqualTo("/t307");
        assertThat(after307.method()).isEqualTo("POST");
        assertThat(after307.body()).isEqualTo("data");
    }

    @Test
    void credentialsAreDroppedOnARedirectToAnotherOriginButKeptOnTheSameOrigin() throws Exception {
        LocalServer a = server();
        LocalServer b = server();
        a.redirect("/cross", 302, b.url("/land"));
        b.respond("/land", 200, "x");
        a.redirect("/same", 302, "/land2");
        a.respond("/land2", 200, "x");
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer secret", "X-Request-Id", "r1", "Accept", "application/json");

        loopbackClient().send(new WebhookRequest(URI.create(a.url("/cross")), "GET", headers, null), NOT_CANCELLED);
        LocalServer.Seen crossOrigin = b.last();
        loopbackClient().send(new WebhookRequest(URI.create(a.url("/same")), "GET", headers, null), NOT_CANCELLED);
        LocalServer.Seen sameOrigin = a.last();

        assertThat(crossOrigin.headers()).doesNotContainKeys("authorization", "x-request-id");
        assertThat(crossOrigin.headers()).containsEntry("accept", "application/json");
        assertThat(sameOrigin.headers()).containsEntry("authorization", "Bearer secret");
    }

    // ---------- size cap, timeouts, cancellation ----------

    @Test
    void aSmallBodyIsNotTruncated() throws Exception {
        LocalServer server = server();
        server.respond("/small", 200, "hello");

        WebhookResponse response = loopbackClient().send(get(server.url("/small")), NOT_CANCELLED);

        assertThat(response.bodyTruncated()).isFalse();
        assertThat(response.bodyBytesRead()).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHugeBodyIsCutAtTheCapWhetherOrNotLengthIsDeclared(boolean declareLength) throws Exception {
        LocalServer server = server();
        server.flood("/big", 5_000_000, declareLength);
        WebhookClient client = client(props(2_000, 1_024, 3), new AddressPolicy(true), HostResolver.SYSTEM);

        WebhookResponse response = client.send(get(server.url("/big")), NOT_CANCELLED);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.bodyTruncated()).isTrue();
        assertThat(response.bodyBytesRead()).isLessThanOrEqualTo(1_025);
    }

    @Test
    void aServerThatNeverAnswersHitsTheReadTimeout() throws Exception {
        LocalServer server = server();
        server.hang("/slow");
        WebhookClient client = client(props(300, 1_048_576, 3), new AddressPolicy(true), HostResolver.SYSTEM);

        assertThatThrownBy(() -> client.send(get(server.url("/slow")), NOT_CANCELLED))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(WebhookRejectedException.class);
    }

    @Test
    void aCancelledCallSendsNothing() throws Exception {
        LocalServer server = server();
        server.respond("/ok", 200, "x");

        assertThatThrownBy(() -> loopbackClient().send(get(server.url("/ok")), () -> true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cancelled");

        assertThat(server.seen()).isEmpty();
    }

    // ---------- DNS seam (rebinding) ----------

    private static HostResolver rebindingTo127() {
        return host -> host.equals("rebind.test")
                ? new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})}
                : InetAddress.getAllByName(host);
    }

    @Test
    void theClientConnectsToTheAddressThatTheResolverReturned() throws Exception {
        LocalServer server = server();
        server.respond("/ok", 200, "x");
        WebhookClient client = client(props(2_000, 1_048_576, 3), new AddressPolicy(true), rebindingTo127());

        WebhookResponse response = client.send(get("http://rebind.test:" + server.port() + "/ok"), NOT_CANCELLED);

        assertThat(response.status()).isEqualTo(200);
        assertThat(server.last().headers()).containsEntry("host", "rebind.test:" + server.port());
    }

    @Test
    void aNameThatResolvesToALoopbackAddressIsRefusedUnderTheStrictPolicy() throws Exception {
        LocalServer server = server();
        server.respond("/ok", 200, "x");
        WebhookClient client = client(props(2_000, 1_048_576, 3), AddressPolicy.strict(), rebindingTo127());

        assertThatThrownBy(() -> client.send(get("http://rebind.test:" + server.port() + "/ok"), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class)
                .hasMessageContaining("not allowed");

        assertThat(server.seen()).isEmpty();
    }

    // ---------- request rules ----------

    @Test
    void forbiddenHeadersMethodsAndBodiesAreRefusedBeforeAnythingIsSent() throws Exception {
        LocalServer server = server();
        server.respond("/ok", 200, "x");
        URI uri = URI.create(server.url("/ok"));

        assertThatThrownBy(() -> loopbackClient().send(
                new WebhookRequest(uri, "GET", Map.of("Host", "evil.example"), null), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);
        assertThatThrownBy(() -> loopbackClient().send(
                new WebhookRequest(uri, "GET", Map.of("X-Forwarded-For", "1.2.3.4"), null), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);
        assertThatThrownBy(() -> loopbackClient().send(
                new WebhookRequest(uri, "GET", Map.of("X-Request-Id", "a\r\nHost: evil"), null), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);
        assertThatThrownBy(() -> loopbackClient().send(
                new WebhookRequest(uri, "TRACE", Map.of(), null), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);
        assertThatThrownBy(() -> loopbackClient().send(
                new WebhookRequest(uri, "GET", Map.of(), "body"), NOT_CANCELLED))
                .isInstanceOf(WebhookRejectedException.class);

        assertThat(server.seen()).isEmpty();
    }

    @Test
    void theRequestTextFormLeavesOutHeadersBodyAndUrlPath() {
        WebhookRequest request = new WebhookRequest(
                URI.create("https://hooks.example.com/secret-path?token=abc"), "POST",
                Map.of("Authorization", "Bearer hunter2"), "private body");

        assertThat(request.toString())
                .contains("hooks.example.com")
                .doesNotContain("hunter2", "private body", "secret-path", "token");
    }
}
