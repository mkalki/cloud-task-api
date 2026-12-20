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
 * Real HTTP on a real port. MockMvc skips the servlet container's error dispatch, so it cannot see
 * a 403 that turns into 401 on its way out. This test can.
 *
 * <p>The random port gives this class its own Spring context. It is closed afterwards so its
 * connection pool does not count against the shared test database's connection limit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminWorkersHttpIntegrationTest extends IntegrationTestConfig {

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

    @Test
    void overRealHttpTheStatusCodesAre401WithoutATokenAnd403ForAUserAnd200ForAnAdmin() throws Exception {
        String user = registerAndLogin("http-user", false);
        String admin = registerAndLogin("http-admin", true);

        assertThat(send("GET", "/api/v1/admin/workers", null, null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/admin/workers", user, null).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/v1/admin/workers", admin, null).statusCode()).isEqualTo(200);
    }
}
