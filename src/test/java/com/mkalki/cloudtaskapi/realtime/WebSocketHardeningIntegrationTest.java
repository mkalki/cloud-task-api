package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.CloudTaskApiApplication;
import com.mkalki.cloudtaskapi.config.IntegrationTestConfig;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.CloseStatus;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

import static com.mkalki.cloudtaskapi.realtime.RawStompSocket.connectFrame;
import static com.mkalki.cloudtaskapi.realtime.RawStompSocket.frame;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * The limits around the open /ws handshake, against a real server: deadlines, origins, frame size, the command and
 * destination allowlists under hand-written frames, token expiry, and two API instances side by side.
 * A short connect timeout and check interval keep the deadline tests fast.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("api")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = {
        "cloudtask.realtime.connect-timeout=PT1S",
        "cloudtask.realtime.session-check-interval=PT0.2S"
})
class WebSocketHardeningIntegrationTest extends IntegrationTestConfig {

    private static final Duration SETUP = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private Environment environment;

    @Value("${jwt.secret}")
    private String jwtSecret;

    /** A second API instance on its own port, sharing only PostgreSQL and Redis with the first. */
    private ConfigurableApplicationContext secondApi;
    private int secondPort;

    @BeforeAll
    void startSecondApiInstance() {
        secondApi = new SpringApplicationBuilder(CloudTaskApiApplication.class)
                .profiles("api")
                .properties(
                        "server.port=0",
                        "spring.datasource.url=" + environment.getProperty("spring.datasource.url"),
                        "spring.datasource.username=" + environment.getProperty("spring.datasource.username"),
                        "spring.datasource.password=" + environment.getProperty("spring.datasource.password"),
                        "spring.data.redis.host=" + environment.getProperty("spring.data.redis.host"),
                        "spring.data.redis.port=" + environment.getProperty("spring.data.redis.port"))
                .run();
        secondPort = secondApi.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    @AfterAll
    void stopSecondApiInstance() {
        secondApi.close();
    }

    // ---------- unauthenticated sockets ----------

    @Test
    void aSocketThatNeverSendsConnectIsClosedAfterTheConnectTimeout() throws Exception {
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            CloseStatus status = await().atMost(SETUP).until(() -> socket.closed.getNow(null), s -> s != null);
            assertThat(status.getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
        }
    }

    @Test
    void heartBeatsAloneDoNotKeepAnUnauthenticatedSocketOpen() throws Exception {
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send("\n");
            socket.send("\n");
            CloseStatus status = await().atMost(SETUP).until(() -> socket.closed.getNow(null), s -> s != null);
            // Spring itself refuses a heart-beat before CONNECT (1002); otherwise the guard's deadline would (1008).
            assertThat(status.getCode()).isIn(
                    CloseStatus.PROTOCOL_ERROR.getCode(), CloseStatus.POLICY_VIOLATION.getCode());
            assertThat(socket.received("CONNECTED")).isFalse();
        }
    }

    @Test
    void anAuthenticatedClientThatSendsHeartBeatsStaysConnectedAndReceivesEvents() throws Exception {
        String name = register("beats");
        long userId = userId(name);
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            // What the dashboard sends: heart-beats both ways every 10 s.
            socket.send(frame("CONNECT", "accept-version:1.2", "heart-beat:10000,10000",
                    "Authorization:Bearer " + login(name)));
            await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
            socket.send(frame("SUBSCRIBE", "id:1", "destination:" + StompAuthInterceptor.USER_DESTINATION));
            socket.send("\n");
            socket.send("\n");

            await().atMost(SETUP).pollInterval(Duration.ofMillis(100)).until(() -> {
                publishOnce(userId);
                return socket.received("MESSAGE");
            });
            assertThat(socket.closed).isNotDone();
            assertThat(socket.received("ERROR")).isFalse();
        }
    }

    @Test
    void anOversizedFrameClosesTheSocketWithoutAConnect() throws Exception {
        String token = login(register("big"));
        String padding = "x".repeat(20_000);
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send(frame("CONNECT", "accept-version:1.2", "padding:" + padding, "Authorization:Bearer " + token));
            await().atMost(SETUP).until(socket.closed::isDone);
            assertThat(socket.received("CONNECTED")).isFalse();
        }
    }

    @Test
    void aHandshakeFromAnotherSiteIsRefusedAndTheOwnOriginIsAccepted() throws Exception {
        assertThatThrownBy(() -> RawStompSocket.open(port, "http://evil.example"));

        try (RawStompSocket socket = RawStompSocket.open(port, "http://localhost:" + port)) {
            assertThat(socket.closed).isNotDone();
        }
    }

    // ---------- frames a well-behaved client never sends ----------

    @Test
    void framesBeforeConnectAreRefused() throws Exception {
        String[] frames = {
                frame("SUBSCRIBE", "id:1", "destination:" + StompAuthInterceptor.USER_DESTINATION),
                frame("SEND", "destination:/app/anything"),
                frame("UNSUBSCRIBE", "id:1"),
        };
        for (String early : frames) {
            try (RawStompSocket socket = RawStompSocket.open(port)) {
                socket.send(early);
                await(early).atMost(SETUP).until(() -> socket.received("ERROR") && socket.closed.isDone());
            }
        }
    }

    @Test
    void aSecondConnectOnTheSameSocketIsRefused() throws Exception {
        String token = login(register("first"));
        String adminName = register("second-admin");
        jdbc.update("update users set role = 'ADMIN' where username = ?", adminName);
        String adminToken = login(adminName);

        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send(connectFrame(token));
            await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
            // Trying to turn a plain session into an admin one.
            socket.send(connectFrame(adminToken));
            await().atMost(SETUP).until(() -> socket.received("ERROR") && socket.closed.isDone());
        }
    }

    @Test
    void clientCommandsOtherThanSubscribeAreRefusedAfterConnect() throws Exception {
        String token = login(register("commands"));
        String[] frames = {
                frame("SEND", "destination:/app/anything"),
                frame("SEND", "destination:" + StompAuthInterceptor.ADMIN_DESTINATION),
                frame("SEND", "destination:/queue/job-events"),
                frame("ACK", "id:1"),
                frame("NACK", "id:1"),
                frame("BEGIN", "transaction:t1"),
                frame("COMMIT", "transaction:t1"),
                frame("ABORT", "transaction:t1"),
        };
        for (String command : frames) {
            try (RawStompSocket socket = RawStompSocket.open(port)) {
                socket.send(connectFrame(token));
                await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
                socket.send(command);
                await(command).atMost(SETUP).until(() -> socket.received("ERROR") && socket.closed.isDone());
            }
        }
    }

    @Test
    void aRepeatedDestinationHeaderCannotSmuggleInTheAdminTopic() throws Exception {
        String token = login(register("dup-header"));
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send(connectFrame(token));
            await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
            // STOMP: the first of two repeated headers counts, and that is the one checked and the one used.
            socket.send(frame("SUBSCRIBE", "id:1",
                    "destination:" + StompAuthInterceptor.ADMIN_DESTINATION,
                    "destination:" + StompAuthInterceptor.USER_DESTINATION));
            await().atMost(SETUP).until(() -> socket.received("ERROR") && socket.closed.isDone());
        }
    }

    @Test
    void aRefusedSubscribeWithAReceiptGetsAnErrorAndNoReceipt() throws Exception {
        String token = login(register("receipt"));
        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send(connectFrame(token));
            await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
            socket.send(frame("SUBSCRIBE", "id:1", "receipt:r-1", "destination:/topic/**"));
            await().atMost(SETUP).until(() -> socket.received("ERROR") && socket.closed.isDone());
            assertThat(socket.received("RECEIPT")).isFalse();
        }
    }

    @Test
    void unsubscribingDoesNotOpenTheAdminTopic() {
        String token = login(register("resubscribe"));
        try (StompTestClient client = StompTestClient.connect(port, token)) {
            await().atMost(SETUP).until(client.connected::isDone);
            StompSession.Subscription own = client.subscribe(StompAuthInterceptor.USER_DESTINATION);
            own.unsubscribe();
            client.subscribe(StompAuthInterceptor.ADMIN_DESTINATION);
            await().atMost(SETUP).until(client.refused::isDone);
        }
    }

    // ---------- token expiry ----------

    @Test
    void anOpenSocketIsClosedWithCode4001WhenItsTokenExpires() throws Exception {
        String token = tokenValidFor(register("short-lived"), Duration.ofSeconds(3));

        try (RawStompSocket socket = RawStompSocket.open(port)) {
            socket.send(connectFrame(token));
            await().atMost(SETUP).until(() -> socket.received("CONNECTED"));
            socket.send(frame("SUBSCRIBE", "id:1", "destination:" + StompAuthInterceptor.USER_DESTINATION));

            CloseStatus status = await().atMost(SETUP).until(() -> socket.closed.getNow(null), s -> s != null);
            assertThat(status.getCode()).isEqualTo(WebSocketSessionGuard.TOKEN_EXPIRED_CODE);
        }
    }

    // ---------- several API instances ----------

    @Test
    void withTwoApiInstancesEachSessionGetsEachEventExactlyOnce() {
        String name = register("two-tabs");
        long userId = userId(name);
        String token = login(name);
        String otherToken = login(register("two-tabs-other"));

        try (StompTestClient onFirst = StompTestClient.connect(port, token);
             StompTestClient onSecond = StompTestClient.connect(secondPort, token);
             StompTestClient otherOnSecond = StompTestClient.connect(secondPort, otherToken)) {
            awaitSubscribed(onFirst, userId);
            awaitSubscribed(onSecond, userId);
            await().atMost(SETUP).until(otherOnSecond.connected::isDone);
            otherOnSecond.subscribe(StompAuthInterceptor.USER_DESTINATION);

            String event = publishOnce(userId);
            await().atMost(SETUP).until(() -> onFirst.countFor(event) > 0 && onSecond.countFor(event) > 0);
            // A later event has arrived on both, so a duplicate of the first would have arrived too.
            String sentinel = publishOnce(userId);
            await().atMost(SETUP).until(() -> onFirst.countFor(sentinel) > 0 && onSecond.countFor(sentinel) > 0);

            assertThat(onFirst.countFor(event)).isEqualTo(1);
            assertThat(onSecond.countFor(event)).isEqualTo(1);
            assertThat(otherOnSecond.receivedAnythingFor(event)).isFalse();
        }
    }

    // ---------- helpers ----------

    /** Publishes probes until one arrives: a subscription becomes active asynchronously on the server. */
    private void awaitSubscribed(StompTestClient client, long userId) {
        await().atMost(SETUP).until(client.connected::isDone);
        client.subscribe(StompAuthInterceptor.USER_DESTINATION);
        await().atMost(SETUP).pollInterval(Duration.ofMillis(100)).until(() -> {
            String probe = publishOnce(userId);
            return client.receivedAnythingFor(probe) || client.received.stream()
                    .anyMatch(e -> "probe".equals(e.get("type")));
        });
    }

    private String publishOnce(long userId) {
        String jobId = UUID.randomUUID().toString();
        redis.convertAndSend(RedisKeys.JOB_EVENTS, """
                {"jobId":"%s","ownerId":%d,"type":"probe","status":"RUNNING","attempt":1,"ts":"2026-01-01T00:00:00Z"}
                """.formatted(jobId, userId));
        return jobId;
    }

    private String tokenValidFor(String username, Duration lifetime) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(username)
                .issuedAt(new Date(now))
                .expiration(new Date(now + lifetime.toMillis()))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    private String register(String prefix) {
        String username = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        var response = rest.postForEntity("/api/v1/auth/register",
                json(Map.of("username", username, "password", "Password123")), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return username;
    }

    private String login(String username) {
        var response = rest.postForEntity("/api/v1/auth/login",
                json(Map.of("username", username, "password", "Password123")), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return (String) response.getBody().get("accessToken");
    }

    private long userId(String username) {
        return jdbc.queryForObject("select id from users where username = ?", Long.class, username);
    }

    private static HttpEntity<Object> json(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
