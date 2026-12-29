package com.mkalki.cloudtaskapi.config;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the real scripts/smoke/e2e.sh against a small stub of the API. The script is the acceptance check of F10,
 * so it must itself be tested: an earlier version read its HTTP status inside $(...), lost it, and failed on every run.
 * Skipped when no bash with curl and python is found.
 */
class SmokeScriptTest {

    private static final String JOB_STATUS_OK =
            "{\"status\":\"SUCCEEDED\",\"attempt\":1,\"attempts\":[{\"outcome\":\"SUCCEEDED\"}]}";

    private HttpServer server;
    private volatile String workflowStatus;
    private volatile String dStartedAt;

    @BeforeEach
    void startStub() throws IOException {
        workflowStatus = "SUCCEEDED";
        dStartedAt = "2027-01-01T10:00:04Z";
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/v1/auth/register", ex -> reply(ex, 201, "{}"));
        server.createContext("/api/v1/auth/login", ex -> reply(ex, 200, "{\"accessToken\":\"t\"}"));
        server.createContext("/api/v1/workflows", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                reply(ex, 201, "{\"id\":\"w1\"}");
            } else {
                reply(ex, 200, workflowJson());
            }
        });
        server.createContext("/api/v1/jobs/", ex -> reply(ex, 200, JOB_STATUS_OK));
        server.start();
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
    }

    private String workflowJson() {
        return "{\"status\":\"" + workflowStatus + "\",\"jobs\":["
                + job("a", "2027-01-01T10:00:00Z", "2027-01-01T10:00:01Z") + ","
                + job("b", "2027-01-01T10:00:02Z", "2027-01-01T10:00:03Z") + ","
                + job("c", "2027-01-01T10:00:02.5Z", "2027-01-01T10:00:03Z") + ","
                + job("d", dStartedAt, "2027-01-01T10:00:05Z") + "]}";
    }

    private static String job(String key, String startedAt, String finishedAt) {
        return "{\"key\":\"" + key + "\",\"jobId\":\"j-" + key + "\",\"status\":\"SUCCEEDED\","
                + "\"startedAt\":\"" + startedAt + "\",\"finishedAt\":\"" + finishedAt + "\"}";
    }

    private static void reply(HttpExchange ex, int code, String body) throws IOException {
        ex.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    /**
     * Git Bash on Windows, plain bash elsewhere. On Windows a bare "bash" is the WSL launcher, whose localhost is not
     * this JVM's, so it is never used there.
     */
    private static String findBash() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> candidates = windows
                ? List.of("C:\\Program Files\\Git\\bin\\bash.exe")
                : List.of("bash");
        for (String candidate : candidates) {
            try {
                Result check = run(candidate, 20, "-c", "curl --version && (python3 -c '' || python -c '')");
                if (check.exit() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // not usable; try the next candidate
            }
        }
        return null;
    }

    private record Result(int exit, String output) { }

    /** Output goes to a file, not a pipe, so a hung child cannot block this thread past the timeout. */
    private static Result run(String bash, int timeoutSeconds, String... args) throws Exception {
        Path log = Files.createTempFile("smoke-script", ".log");
        try {
            List<String> command = new ArrayList<>();
            command.add(bash);
            command.addAll(List.of(args));
            Process p = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(new File(windowsOrUnixNull())))
                    .start();
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Result(-1, Files.readString(log));
            }
            return new Result(p.exitValue(), Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static String windowsOrUnixNull() {
        return System.getProperty("os.name").toLowerCase().contains("win") ? "NUL" : "/dev/null";
    }

    private Result runScript(String bash) throws Exception {
        return run(bash, 60, "scripts/smoke/e2e.sh", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Test
    void theScriptPassesWhenTheWorkflowSucceedsInOrder() throws Exception {
        String bash = findBash();
        assumeTrue(bash != null, "no bash with curl and python");

        Result result = runScript(bash);

        assertThat(result.output()).contains("SMOKE PASSED");
        assertThat(result.exit()).isZero();
    }

    @Test
    void theScriptFailsWhenAJobStartedBeforeItsDependenciesFinished() throws Exception {
        String bash = findBash();
        assumeTrue(bash != null, "no bash with curl and python");
        dStartedAt = "2027-01-01T10:00:02Z";

        Result result = runScript(bash);

        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.output()).contains("dependency order was not respected");
    }

    @Test
    void theScriptFailsFastWhenTheWorkflowFails() throws Exception {
        String bash = findBash();
        assumeTrue(bash != null, "no bash with curl and python");
        workflowStatus = "FAILED";

        Result result = runScript(bash);

        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.output()).contains("workflow ended FAILED");
    }
}
