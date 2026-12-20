package com.mkalki.cloudtaskapi.job.handler.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.JobHandlerRegistry;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Payload validation (table-driven) and status mapping, against local servers. */
class WebhookHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<AutoCloseable> toClose = new ArrayList<>();

    private final AddressPolicy loopbackPolicy = new AddressPolicy(true);
    private final WebhookClient loopbackClient = track(new WebhookClient(
            new WebhookProperties(true, 2_000, 400, 20_000, 1_048_576, 3), loopbackPolicy, HostResolver.SYSTEM));
    private final WebhookHandler handler = new WebhookHandler(loopbackClient, loopbackPolicy);
    private final WebhookHandler strictHandler = new WebhookHandler(
            track(new WebhookClient(new WebhookProperties(false, 2_000, 400, 20_000, 1_048_576, 3),
                    AddressPolicy.strict(), HostResolver.SYSTEM)),
            AddressPolicy.strict());

    private <T extends AutoCloseable> T track(T closeable) {
        toClose.add(closeable);
        return closeable;
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (AutoCloseable closeable : toClose) {
            closeable.close();
        }
    }

    private LocalServer server() throws Exception {
        return track(new LocalServer().start());
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    private JobContext context(String payload, boolean cancelled) throws Exception {
        return new JobContext(UUID.randomUUID(), 1L, "http.webhook", 1, json(payload), () -> cancelled);
    }

    private JobContext context(String payload) throws Exception {
        return context(payload, false);
    }

    // ---------- registration ----------

    @Test
    void theTypeIsRegisteredInTheAllowlist() {
        JobHandlerRegistry registry = new JobHandlerRegistry(List.of(handler));

        assertThat(registry.isRegistered("http.webhook")).isTrue();
        assertThat(handler.type()).isEqualTo("http.webhook");
    }

    // ---------- payload validation at submit ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"url\": \"https://hooks.example.com/x\"}",
            "{\"url\": \"http://hooks.example.com:8080/x?a=1\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"post\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"GET\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"DELETE\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"X-Request-Id\": \"abc\", \"authorization\": \"Bearer t\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"body\": \"plain text\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"body\": {\"a\": [1, 2]}}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"PUT\", \"body\": 5}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": null, \"headers\": null, \"body\": null}",
            "{\"url\": \"https://8.8.8.8/x\"}",
            "{\"url\": \"https://[2606:4700:4700::1111]/x\"}"
    })
    void validPayloadsAreAccepted(String payload) {
        assertThatCode(() -> handler.validatePayload(json(payload))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]",
            "\"https://hooks.example.com\"",
            "{}",
            "{\"url\": 5}",
            "{\"url\": \"\"}",
            "{\"url\": \"   \"}",
            "{\"url\": null}",
            "{\"url\": \"not a url\"}",
            "{\"url\": \"hooks.example.com/x\"}",
            "{\"url\": \"ftp://hooks.example.com/x\"}",
            "{\"url\": \"file:///etc/passwd\"}",
            "{\"url\": \"gopher://hooks.example.com/\"}",
            "{\"url\": \"javascript:alert(1)\"}",
            "{\"url\": \"http:///nohost\"}",
            "{\"url\": \"http://user:pw@hooks.example.com/\"}",
            "{\"url\": \"http://127.0.0.1/\"}",
            "{\"url\": \"http://127.1/\"}",
            "{\"url\": \"http://10.0.0.1/\"}",
            "{\"url\": \"http://172.16.5.5/\"}",
            "{\"url\": \"http://192.168.1.1/\"}",
            "{\"url\": \"http://169.254.169.254/latest/meta-data/\"}",
            "{\"url\": \"http://100.64.0.1/\"}",
            "{\"url\": \"http://0.0.0.0/\"}",
            "{\"url\": \"http://[::1]/\"}",
            "{\"url\": \"http://[::ffff:10.0.0.1]/\"}",
            "{\"url\": \"http://[fd00::1]/\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"TRACE\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": 5}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": []}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"Host\": \"evil.example\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"Cookie\": \"a=b\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"X-Forwarded-For\": \"1.2.3.4\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"Content-Length\": \"5\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"X-Request-Id\": 5}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"X-Request-Id\": \"a\\r\\nHost: evil\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"Accept\": \"a\", \"accept\": \"b\"}}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"GET\", \"body\": \"x\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"method\": \"DELETE\", \"body\": {}}",
            "{\"url\": \"https://hooks.example.com/x\", \"proxy\": \"http://evil\"}",
            "{\"url\": \"https://hooks.example.com/x\", \"Url\": \"http://evil\"}"
    })
    void invalidPayloadsAreRejectedWithAClearMessage(String payload) throws Exception {
        JsonNode node = json(payload);

        // The strict handler has no loopback switch, so 127.0.0.1 and ::1 must be refused here.
        assertThatThrownBy(() -> strictHandler.validatePayload(node))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessageStartingWith("http.webhook ");
    }

    @Test
    void aTooLongUrlIsRejected() throws Exception {
        JsonNode node = json("{\"url\": \"https://hooks.example.com/" + "a".repeat(WebhookHandler.MAX_URL_LENGTH) + "\"}");

        assertThatThrownBy(() -> handler.validatePayload(node))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessageContaining("at most");
    }

    @Test
    void elevenHeadersAreTooMany() throws Exception {
        StringBuilder headers = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            headers.append(i == 0 ? "" : ",").append("\"X-Request-Id").append(i).append("\":\"v\"");
        }
        JsonNode node = json("{\"url\": \"https://hooks.example.com/x\", \"headers\": {" + headers + "}}");

        assertThatThrownBy(() -> handler.validatePayload(node))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessageContaining("at most");
    }

    @Test
    void theLoopbackSwitchOpensOnlyLoopbackAtSubmit() throws Exception {
        assertThatCode(() -> handler.validatePayload(json("{\"url\": \"http://127.0.0.1:8080/x\"}")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> handler.validatePayload(json("{\"url\": \"http://10.0.0.1/x\"}")))
                .isInstanceOf(InvalidJobRequestException.class);
    }

    @Test
    void validationMessagesNeverEchoTheClientsValues() throws Exception {
        JsonNode badUrl = json("{\"url\": \"ftp://secret-host-91.example.com/token-abc\"}");
        JsonNode badField = json("{\"url\": \"https://hooks.example.com\", \"zz-secret-field\": 1}");
        JsonNode badHeader = json("{\"url\": \"https://hooks.example.com\", \"headers\": {\"X-Zz-Secret\": \"v\"}}");

        assertThatThrownBy(() -> handler.validatePayload(badUrl)).hasMessageNotContaining("secret-host-91");
        assertThatThrownBy(() -> handler.validatePayload(badField)).hasMessageNotContaining("zz-secret-field");
        assertThatThrownBy(() -> handler.validatePayload(badHeader)).hasMessageNotContaining("Zz-Secret");
    }

    // ---------- running ----------

    @Test
    void aPostWithAJsonBodySendsJsonAndSucceedsOn2xx() throws Exception {
        LocalServer server = server();
        server.respond("/hook", 200, "ok");
        String payload = "{\"url\": \"" + server.url("/hook") + "\", \"body\": {\"event\": \"done\"},"
                + " \"headers\": {\"X-Request-Id\": \"job-1\"}}";

        handler.handle(context(payload));

        LocalServer.Seen seen = server.last();
        assertThat(seen.method()).isEqualTo("POST");
        assertThat(seen.body()).isEqualTo("{\"event\":\"done\"}");
        assertThat(seen.headers().get("content-type")).startsWith("application/json");
        assertThat(seen.headers()).containsEntry("x-request-id", "job-1");
    }

    @Test
    void aTextBodyIsSentAsIsAndAGetSendsNoBody() throws Exception {
        LocalServer server = server();
        server.respond("/text", 204, null);
        server.respond("/get", 200, "x");

        handler.handle(context("{\"url\": \"" + server.url("/text") + "\", \"method\": \"PUT\", \"body\": \"plain\"}"));
        LocalServer.Seen put = server.last();
        handler.handle(context("{\"url\": \"" + server.url("/get") + "\", \"method\": \"get\"}"));
        LocalServer.Seen get = server.last();

        assertThat(put.method()).isEqualTo("PUT");
        assertThat(put.body()).isEqualTo("plain");
        assertThat(get.method()).isEqualTo("GET");
        assertThat(get.body()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201, 202, 204})
    void successStatusesFinishNormally(int status) throws Exception {
        LocalServer server = server();
        server.respond("/s", status, null);

        assertThatCode(() -> handler.handle(context("{\"url\": \"" + server.url("/s") + "\"}")))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 429, 500, 502, 503, 504})
    void retryableStatusesThrowAnOrdinaryException(int status) throws Exception {
        LocalServer server = server();
        server.respond("/s", status, null);

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/s") + "\"}")))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("HTTP " + status)
                .hasMessageContaining("retryable");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 405, 410, 422})
    void otherClientErrorsArePermanentFailures(int status) throws Exception {
        LocalServer server = server();
        server.respond("/s", status, null);

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/s") + "\"}")))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("HTTP " + status);
    }

    @Test
    void aRedirectWithoutALocationIsAPermanentFailure() throws Exception {
        LocalServer server = server();
        server.respond("/r", 302, null);

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/r") + "\"}")))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("HTTP 302");
    }

    @Test
    void aRedirectToTheMetadataAddressIsAPermanentFailureAndIsNeverFollowed() throws Exception {
        LocalServer server = server();
        server.redirect("/r", 302, "http://169.254.169.254/latest/meta-data/");

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/r") + "\"}")))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("not allowed");

        assertThat(server.seen()).hasSize(1);
    }

    @Test
    void tooManyRedirectsIsAPermanentFailure() throws Exception {
        LocalServer server = server();
        server.redirect("/loop", 302, "/loop");

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/loop") + "\"}")))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("Too many redirects");
    }

    @Test
    void aPrivateTargetIsRefusedWhenTheJobRunsEvenIfItGotPastSubmit() throws Exception {
        // The strict handler has no loopback switch, so it refuses the local server at run time.
        LocalServer server = server();
        server.respond("/hook", 200, "x");

        assertThatThrownBy(() -> strictHandler.handle(context("{\"url\": \"" + server.url("/hook") + "\"}")))
                .isInstanceOf(PermanentJobFailure.class);

        assertThat(server.seen()).isEmpty();
    }

    @Test
    void aServerThatNeverAnswersIsARetryableFailure() throws Exception {
        LocalServer server = server();
        server.hang("/slow");

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/slow") + "\"}")))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(PermanentJobFailure.class)
                .hasMessageStartingWith("http.webhook call failed");
    }

    @Test
    void aConnectionRefusedIsARetryableFailure() throws Exception {
        int closedPort;
        try (LocalServer closed = new LocalServer().start()) {
            closedPort = closed.port();
        }

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"http://127.0.0.1:" + closedPort + "/x\"}")))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(PermanentJobFailure.class);
    }

    @Test
    void aCancelledRunSendsNothing() throws Exception {
        LocalServer server = server();
        server.respond("/hook", 200, "x");

        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"" + server.url("/hook") + "\"}", true)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(server.seen()).isEmpty();
    }

    @Test
    void errorMessagesNeverContainTheUrlHeadersOrBody() throws Exception {
        LocalServer server = server();
        server.respond("/secret-path-77", 404, "x");
        server.respond("/hang-secret-88", 200, "x");
        String payload = "{\"url\": \"" + server.url("/secret-path-77") + "?token=tok-123\","
                + " \"headers\": {\"Authorization\": \"Bearer bearer-456\"}, \"body\": \"private-789\"}";

        assertThatThrownBy(() -> handler.handle(context(payload)))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageNotContaining("secret-path-77")
                .hasMessageNotContaining("tok-123")
                .hasMessageNotContaining("bearer-456")
                .hasMessageNotContaining("private-789");
        assertThatThrownBy(() -> handler.handle(context(payload, true)))
                .hasMessageNotContaining("secret-path-77")
                .hasMessageNotContaining("tok-123");
    }

    @Test
    void statusMappingTable() {
        assertThatCode(() -> WebhookHandler.checkStatus(200)).doesNotThrowAnyException();
        assertThatCode(() -> WebhookHandler.checkStatus(299)).doesNotThrowAnyException();
        assertThatThrownBy(() -> WebhookHandler.checkStatus(199)).isInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(300)).isInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(399)).isInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(407)).isInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(408)).isNotInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(409)).isInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(429)).isNotInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(500)).isNotInstanceOf(PermanentJobFailure.class);
        assertThatThrownBy(() -> WebhookHandler.checkStatus(599)).isNotInstanceOf(PermanentJobFailure.class);
    }
}
