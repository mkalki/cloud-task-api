package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.CloudTaskApiApplication;
import com.mkalki.cloudtaskapi.config.IntegrationTestConfig;
import com.mkalki.cloudtaskapi.job.FailedRun;
import com.mkalki.cloudtaskapi.job.JobAttemptOutcome;
import com.mkalki.cloudtaskapi.job.JobFailureService;
import com.mkalki.cloudtaskapi.queue.RedisKeys;
import com.mkalki.cloudtaskapi.worker.ClaimedJob;
import com.mkalki.cloudtaskapi.worker.JobRunService;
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
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * F6 end to end: a real STOMP client against the API (profile "api" only, on a random port), and a second Spring
 * context with profile "worker" only that stands in for a worker JVM. The worker context shares nothing with the API
 * context except PostgreSQL and Redis, so every event it causes reaches the browser through Redis Pub/Sub.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("api")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealtimeIntegrationTest extends IntegrationTestConfig {

    private static final Duration LIVE = Duration.ofSeconds(2);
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

    private ConfigurableApplicationContext workerJvm;
    private JobRunService workerRunService;
    private JobFailureService workerFailureService;

    @BeforeAll
    void startWorkerContext() {
        workerJvm = new SpringApplicationBuilder(CloudTaskApiApplication.class)
                .profiles("worker")
                .properties(
                        "server.port=0",
                        "spring.datasource.url=" + environment.getProperty("spring.datasource.url"),
                        "spring.datasource.username=" + environment.getProperty("spring.datasource.username"),
                        "spring.datasource.password=" + environment.getProperty("spring.datasource.password"),
                        "spring.data.redis.host=" + environment.getProperty("spring.data.redis.host"),
                        "spring.data.redis.port=" + environment.getProperty("spring.data.redis.port"))
                .run();
        workerRunService = workerJvm.getBean(JobRunService.class);
        workerFailureService = workerJvm.getBean(JobFailureService.class);
    }

    @AfterAll
    void stopWorkerContext() {
        workerJvm.close();
    }

    // ---------- who may connect ----------

    @Test
    void connectWithoutATokenIsRefused() {
        try (StompTestClient client = StompTestClient.connect(port, null)) {
            await().atMost(SETUP).until(client.refused::isDone);
            assertThat(client.connected).isNotDone();
        }
    }

    @Test
    void connectWithAGarbageTokenIsRefused() {
        try (StompTestClient client = StompTestClient.connect(port, "not-a-jwt")) {
            await().atMost(SETUP).until(client.refused::isDone);
            assertThat(client.connected).isNotDone();
        }
    }

    @Test
    void connectWithAnExpiredTokenIsRefused() {
        String username = register("expired");
        String expired = Jwts.builder()
                .subject(username)
                .issuedAt(new Date(System.currentTimeMillis() - 7_200_000))
                .expiration(new Date(System.currentTimeMillis() - 3_600_000))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)))
                .compact();

        try (StompTestClient client = StompTestClient.connect(port, expired)) {
            await().atMost(SETUP).until(client.refused::isDone);
            assertThat(client.connected).isNotDone();
        }
    }

    @Test
    void connectWithAValidTokenIsAccepted() {
        String token = login(register("valid"));

        try (StompTestClient client = StompTestClient.connect(port, token)) {
            await().atMost(SETUP).until(client.connected::isDone);
            assertThat(client.refused).isNotDone();
        }
    }

    // ---------- who may subscribe to what ----------

    @Test
    void aNonAdminSubscribingToTheAdminTopicIsRefused() {
        String token = login(register("not-admin"));

        try (StompTestClient client = StompTestClient.connect(port, token)) {
            await().atMost(SETUP).until(client.connected::isDone);
            client.subscribe(StompAuthInterceptor.ADMIN_DESTINATION);
            await().atMost(SETUP).until(client.refused::isDone);
        }
    }

    @Test
    void thereIsNoWayToListenToAnotherUsersDestination() {
        String victimName = register("victim");
        long victimId = userId(victimName);
        String token = login(register("snoop"));

        List<String> destinations = List.of(
                "/user/" + victimId + "/queue/job-events",
                "/queue/job-events-user" + UUID.randomUUID(),
                "/queue/job-events",
                "/user/queue/job-events/",
                "/topic/admin/events/",
                "/topic/something-else");
        for (String destination : destinations) {
            try (StompTestClient client = StompTestClient.connect(port, token)) {
                await().atMost(SETUP).until(client.connected::isDone);
                client.subscribe(destination);
                await("subscribing to " + destination).atMost(SETUP).until(client.refused::isDone);
            }
        }
    }

    @Test
    void aClientCannotSendMessages() {
        String sender = register("sender");
        String victim = register("sent-to");
        String token = login(sender);

        try (StompTestClient client = StompTestClient.connect(port, token)) {
            await().atMost(SETUP).until(client.connected::isDone);
            client.connected.join().send("/user/" + userId(victim) + "/queue/job-events", Map.of());
            await().atMost(SETUP).until(client.refused::isDone);
        }
    }

    // ---------- who receives what ----------

    @Test
    void aUserReceivesTheirOwnEventsAndNeverAnotherUsers() {
        String nameA = register("owner-a");
        String nameB = register("owner-b");
        String tokenA = login(nameA);
        String tokenB = login(nameB);

        try (StompTestClient a = StompTestClient.connect(port, tokenA);
             StompTestClient b = StompTestClient.connect(port, tokenB)) {
            awaitSubscribed(a, userId(nameA), StompAuthInterceptor.USER_DESTINATION);
            awaitSubscribed(b, userId(nameB), StompAuthInterceptor.USER_DESTINATION);

            String jobOfA = submitDemoJob(tokenA);
            String jobOfB = submitDemoJob(tokenB);

            await().atMost(LIVE).until(() -> a.receivedJob(jobOfA, "PENDING"));
            await().atMost(LIVE).until(() -> b.receivedJob(jobOfB, "PENDING"));

            // The sentinel: A's cancel is published after B's submit. When A has received it, B's earlier event
            // has long since been bridged, so A not having it means it was filtered, not that it is still on its way.
            cancel(tokenA, jobOfA);
            await().atMost(LIVE).until(() -> a.receivedJob(jobOfA, "CANCELLED"));

            assertThat(a.receivedAnythingFor(jobOfB)).isFalse();
            assertThat(b.receivedAnythingFor(jobOfA)).isFalse();
            assertThat(a.received).allSatisfy(event ->
                    assertThat(event.get("ownerId")).isEqualTo((int) userId(nameA)));
        }
    }

    @Test
    void anEventCarriesNoPayloadAndNoErrorText() {
        String name = register("shape");
        String token = login(name);

        try (StompTestClient client = StompTestClient.connect(port, token)) {
            awaitSubscribed(client, userId(name), StompAuthInterceptor.USER_DESTINATION);
            String jobId = submitDemoJob(token);
            await().atMost(LIVE).until(() -> client.receivedJob(jobId, "PENDING"));

            Map<String, Object> event = client.received.stream()
                    .filter(e -> jobId.equals(e.get("jobId"))).findFirst().orElseThrow();
            assertThat(event.keySet()).containsExactlyInAnyOrder(
                    "jobId", "ownerId", "type", "status", "attempt", "ts");
            assertThat(event).containsEntry("type", "demo.work").containsEntry("attempt", 0);
        }
    }

    @Test
    void statusChangesMadeInAnotherJvmReachTheBrowserWithinTwoSeconds() {
        String name = register("worker-flow");
        String token = login(name);

        try (StompTestClient client = StompTestClient.connect(port, token)) {
            awaitSubscribed(client, userId(name), StompAuthInterceptor.USER_DESTINATION);
            String jobId = submitDemoJob(token);
            await().atMost(LIVE).until(() -> client.receivedJob(jobId, "PENDING"));

            // No scheduler runs in this context, so the test stands in for the promoter.
            jdbc.update("update jobs set status = 'QUEUED' where id = ?", UUID.fromString(jobId));

            ClaimedJob claimed = workerRunService.claim(UUID.fromString(jobId), "worker-jvm-1", 30_000).orElseThrow();
            await().atMost(LIVE).until(() -> client.receivedJob(jobId, "RUNNING"));

            assertThat(workerRunService.succeed(claimed)).isTrue();
            await().atMost(LIVE).until(() -> client.receivedJob(jobId, "SUCCEEDED"));

            Map<String, Object> running = client.received.stream()
                    .filter(e -> jobId.equals(e.get("jobId")) && "RUNNING".equals(e.get("status")))
                    .findFirst().orElseThrow();
            assertThat(running).containsEntry("attempt", 1);
        }
    }

    @Test
    void aDeadJobReachesItsOwnerAndTheAdminTopicOnly() {
        String ownerName = register("dead-owner");
        String otherName = register("dead-other");
        String adminName = register("dead-admin");
        jdbc.update("update users set role = 'ADMIN' where username = ?", adminName);
        String ownerToken = login(ownerName);

        try (StompTestClient owner = StompTestClient.connect(port, ownerToken);
             StompTestClient other = StompTestClient.connect(port, login(otherName));
             StompTestClient admin = StompTestClient.connect(port, login(adminName))) {
            awaitSubscribed(owner, userId(ownerName), StompAuthInterceptor.USER_DESTINATION);
            awaitSubscribed(other, userId(otherName), StompAuthInterceptor.USER_DESTINATION);
            awaitSubscribed(admin, userId(adminName), StompAuthInterceptor.ADMIN_DESTINATION);

            String jobId = submitDemoJob(ownerToken);
            jdbc.update("update jobs set status = 'QUEUED' where id = ?", UUID.fromString(jobId));
            ClaimedJob claimed = workerRunService.claim(UUID.fromString(jobId), "worker-jvm-2", 30_000).orElseThrow();

            workerFailureService.recordFailure(
                    new FailedRun(claimed.id(), claimed.type(), claimed.attempt(), claimed.maxAttempts(),
                            claimed.priority(), claimed.workerId(), claimed.startedAt()),
                    JobAttemptOutcome.FAILED, "boom", true);

            await().atMost(LIVE).until(() -> owner.receivedJob(jobId, "DEAD"));
            await().atMost(LIVE).until(() -> admin.receivedJob(jobId, "DEAD"));
            // Another user's session never saw it.
            assertThat(other.receivedAnythingFor(jobId)).isFalse();
            List<Object> adminStatuses = admin.received.stream()
                    .filter(e -> jobId.equals(e.get("jobId")))
                    .map(e -> e.get("status"))
                    .toList();
            assertThat(adminStatuses).containsOnly("DEAD");
            // The error text stays out of the event.
            assertThat(admin.received.toString()).doesNotContain("boom");
        }
    }

    // ---------- helpers ----------

    /**
     * Subscribing is asynchronous on the server, and an event published before the broker has registered the
     * subscription is lost (that is the point of ADR 009). So the test publishes a probe event until one arrives.
     */
    private void awaitSubscribed(StompTestClient client, long userId, String destination) {
        await().atMost(SETUP).until(client.connected::isDone);
        client.subscribe(destination);
        String probeId = UUID.randomUUID().toString();
        String probe = """
                {"jobId":"%s","ownerId":%d,"type":"probe","status":"DEAD","attempt":0,"ts":"2026-01-01T00:00:00Z"}
                """.formatted(probeId, userId);
        await().atMost(SETUP).pollInterval(Duration.ofMillis(100)).until(() -> {
            redis.convertAndSend(RedisKeys.JOB_EVENTS, probe);
            return client.receivedJob(probeId, "DEAD");
        });
    }

    private String register(String prefix) {
        String username = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        var response = rest.postForEntity("/api/v1/auth/register",
                json(Map.of("username", username, "password", "Password123"), null), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return username;
    }

    private String login(String username) {
        var response = rest.postForEntity("/api/v1/auth/login",
                json(Map.of("username", username, "password", "Password123"), null), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return (String) response.getBody().get("accessToken");
    }

    private long userId(String username) {
        return jdbc.queryForObject("select id from users where username = ?", Long.class, username);
    }

    private String submitDemoJob(String token) {
        var response = rest.postForEntity("/api/v1/jobs",
                json(Map.of("type", "demo.work", "payload", Map.of("durationMs", 10)), token), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return (String) response.getBody().get("id");
    }

    private void cancel(String token, String jobId) {
        var response = rest.postForEntity("/api/v1/jobs/" + jobId + "/cancel", json(null, token), Map.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
    }

    private static HttpEntity<Object> json(Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return new HttpEntity<>(body, headers);
    }
}
