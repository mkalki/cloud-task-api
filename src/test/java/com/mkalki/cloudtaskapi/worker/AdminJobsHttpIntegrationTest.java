package com.mkalki.cloudtaskapi.worker;

import com.jayway.jsonpath.JsonPath;
import com.mkalki.cloudtaskapi.config.IntegrationTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP on a real port, for the same reason as {@link AdminWorkersHttpIntegrationTest}: a 403 must stay a 403
 * after the servlet container's error dispatch. Every admin job and queue endpoint is checked, and every
 * successful call must leave an audit row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminJobsHttpIntegrationTest extends IntegrationTestConfig {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String token, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, json == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String registerAndLogin(String prefix, boolean admin) throws Exception {
        String username = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String credentials = "{\"username\": \"" + username + "\", \"password\": \"Password123\"}";
        assertThat(send("POST", "/api/v1/auth/register", null, credentials).statusCode()).isEqualTo(201);
        if (admin) {
            jdbc.update("update users set role = 'ADMIN' where username = ?", username);
        }
        HttpResponse<String> login = send("POST", "/api/v1/auth/login", null, credentials);
        assertThat(login.statusCode()).isEqualTo(200);
        return JsonPath.read(login.body(), "$.accessToken");
    }

    private long userId(String token) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        String username = JsonPath.read(payload, "$.sub");
        return jdbc.queryForObject("select id from users where username = ?", Long.class, username);
    }

    private long audit(String action, String token) {
        return jdbc.queryForObject(
                "select count(*) from audit_logs where action = ? and user_id = ?", Long.class, action, userId(token));
    }

    private UUID insertDeadJob(String ownerToken) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into jobs (id, owner_id, type, payload, priority, status, attempt, max_attempts, timeout_seconds,
                                  run_at, created_at, updated_at, finished_at, last_error)
                values (?, ?, 'demo.work', '{}'::jsonb, 5, 'DEAD', 3, 3, 300, now(), now(), now(), now(), 'boom')
                """, id, userId(ownerToken));
        return id;
    }

    @Test
    void overRealHttpTheAdminJobAndQueueEndpointsAnswer401403AndTheirSuccessCodes() throws Exception {
        String user = registerAndLogin("http-dlq-user", false);
        String admin = registerAndLogin("http-dlq-admin", true);
        UUID forRetry = insertDeadJob(user);
        UUID forDelete = insertDeadJob(user);
        UUID unknown = UUID.randomUUID();

        // 401 without a token
        assertThat(send("GET", "/api/v1/admin/jobs", null, null).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/api/v1/admin/jobs/" + forRetry + "/retry", null, null).statusCode()).isEqualTo(401);
        assertThat(send("DELETE", "/api/v1/admin/jobs/" + forDelete, null, null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/admin/queues", null, null).statusCode()).isEqualTo(401);

        // 403 for an ordinary user, and the jobs are untouched
        assertThat(send("GET", "/api/v1/admin/jobs", user, null).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/api/v1/admin/jobs/" + forRetry + "/retry", user, null).statusCode()).isEqualTo(403);
        assertThat(send("DELETE", "/api/v1/admin/jobs/" + forDelete, user, null).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/v1/admin/queues", user, null).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select count(*) from jobs where id in (?, ?) and status = 'DEAD'",
                Integer.class, forRetry, forDelete)).isEqualTo(2);

        // the administrator
        HttpResponse<String> list = send("GET", "/api/v1/admin/jobs", admin, null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(forRetry.toString()).contains(forDelete.toString());
        HttpResponse<String> retry = send("POST", "/api/v1/admin/jobs/" + forRetry + "/retry", admin, null);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat((String) JsonPath.read(retry.body(), "$.status")).isEqualTo("PENDING");
        assertThat(send("DELETE", "/api/v1/admin/jobs/" + forDelete, admin, null).statusCode()).isEqualTo(204);
        HttpResponse<String> queues = send("GET", "/api/v1/admin/queues", admin, null);
        assertThat(queues.statusCode()).isEqualTo(200);
        assertThat((Integer) JsonPath.read(queues.body(), "$.scheduled")).isGreaterThanOrEqualTo(1);
        assertThat(send("POST", "/api/v1/admin/jobs/" + unknown + "/retry", admin, null).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", "/api/v1/admin/jobs/" + forRetry, admin, null).statusCode())
                .as("the retried job is PENDING now, not DEAD").isEqualTo(409);

        // every successful admin call wrote one audit row
        assertThat(audit("ADMIN_JOBS_VIEWED", admin)).isEqualTo(1);
        assertThat(audit("ADMIN_JOB_RETRIED", admin)).isEqualTo(1);
        assertThat(audit("ADMIN_JOB_DELETED", admin)).isEqualTo(1);
        assertThat(audit("ADMIN_QUEUES_VIEWED", admin)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where action like 'ADMIN_%' and user_id = ?",
                Long.class, userId(user))).isZero();
    }
}
