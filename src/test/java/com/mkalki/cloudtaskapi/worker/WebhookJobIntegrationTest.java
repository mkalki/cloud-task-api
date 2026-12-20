package com.mkalki.cloudtaskapi.worker;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A real worker runs http.webhook jobs against a local server. The switch below lets the webhook client
 * reach 127.0.0.1 only. Redirects to other private addresses must still be refused.
 */
@WorkerTestContext
@TestPropertySource(properties = "cloudtask.webhook.allow-loopback=true")
@ExtendWith(OutputCaptureExtension.class)
class WebhookJobIntegrationTest extends WorkerTestSupport {

    private HttpServer server;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile String lastBody;
    private volatile String lastAuthorization;
    private volatile String lastMethod;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        server.createContext("/hook-secret-path-7", exchange -> {
            lastMethod = exchange.getRequestMethod();
            lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            answer(exchange, 200);
        });
        server.createContext("/missing", exchange -> answer(exchange, 404));
        server.createContext("/unavailable", exchange -> answer(exchange, 503));
        server.createContext("/to-metadata", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data/");
            answer(exchange, 302);
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void answer(HttpExchange exchange, int status) throws IOException {
        calls.add(exchange.getRequestURI().getPath());
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private UUID submitWebhook(String payload) throws Exception {
        return submitWebhook(payload, 3);
    }

    private UUID submitWebhook(String payload, int maxAttempts) throws Exception {
        return submitJob(token, "http.webhook", 5, payload, 300, maxAttempts);
    }

    private String lastError(UUID id) {
        return jdbc.queryForObject("select last_error from jobs where id = ?", String.class, id);
    }

    @Test
    void aWebhookJobCallsTheServerSucceedsAndLeavesNoSecretsInTheLog(CapturedOutput output) throws Exception {
        UUID id = submitWebhook("{\"url\": \"" + url("/hook-secret-path-7") + "?token=tok-9f3a\","
                + " \"headers\": {\"Authorization\": \"Bearer bearer-secret-5d1\"},"
                + " \"body\": {\"event\": \"done\", \"email\": \"private-person-77@example.com\"}}");
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "SUCCEEDED");

        assertThat(lastMethod).isEqualTo("POST");
        assertThat(lastAuthorization).isEqualTo("Bearer bearer-secret-5d1");
        assertThat(lastBody).contains("\"event\":\"done\"");
        assertThat(outcomesOf(id)).containsExactly("SUCCEEDED");
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(output.getAll()).contains("job finished jobId=" + id));
        assertThat(output.getAll())
                .contains("webhook finished jobId=" + id)
                .doesNotContain("tok-9f3a", "bearer-secret-5d1", "private-person-77", "hook-secret-path-7");
    }

    @Test
    void aPermanentErrorStatusKillsTheJobWithTheStatusInLastError() throws Exception {
        UUID id = submitWebhook("{\"url\": \"" + url("/missing") + "\"}");
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(lastError(id)).contains("HTTP 404").contains("not retryable");
        assertThat(outcomesOf(id)).containsExactly("FAILED");
        // The job had 3 attempts, and a 4xx still stopped it after the first one.
        assertThat(jdbc.queryForObject("select attempt from jobs where id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(calls).containsExactly("/missing");
    }

    @Test
    void aRetryableStatusIsRetriedUntilTheAttemptsAreUsedUp() throws Exception {
        UUID id = submitWebhook("{\"url\": \"" + url("/unavailable") + "\"}");
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatusPromoting(id, "DEAD");

        assertThat(outcomesOf(id)).containsExactly("FAILED", "FAILED", "FAILED");
        assertThat(calls).containsExactly("/unavailable", "/unavailable", "/unavailable");
        assertThat(lastError(id)).contains("HTTP 503").contains("retryable");
    }

    @Test
    void aRetryableStatusOnTheLastAttemptKillsTheJobWithTheStatusInLastError() throws Exception {
        UUID id = submitWebhook("{\"url\": \"" + url("/unavailable") + "\"}", 1);
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(lastError(id)).contains("HTTP 503").contains("retryable");
        assertThat(outcomesOf(id)).containsExactly("FAILED");
    }

    @Test
    void aRedirectToTheMetadataAddressIsRefusedAndNotFollowed() throws Exception {
        UUID id = submitWebhook("{\"url\": \"" + url("/to-metadata") + "\"}");
        promoteAll();
        startWorker(props(1, 30_000));

        awaitStatus(id, "DEAD");

        assertThat(lastError(id)).contains("not allowed");
        assertThat(calls).containsExactly("/to-metadata");
    }
}
