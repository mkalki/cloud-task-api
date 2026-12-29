package com.mkalki.cloudtaskapi.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behind Nginx the app sees plain HTTP from the proxy. With server.forward-headers-strategy=native, Tomcat takes the
 * scheme and client address from X-Forwarded-Proto and X-Forwarded-For, but only when the request comes from a
 * private or loopback address. Real HTTP is needed: MockMvc does not run Tomcat's valves. The test client connects
 * from 127.0.0.1, which counts as a trusted proxy.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ForwardedHeadersHttpIntegrationTest extends IntegrationTestConfig {

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    private String apiDocs(String forwardedProto) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v3/api-docs"));
        if (forwardedProto != null) {
            request.header("X-Forwarded-Proto", forwardedProto)
                    .header("X-Forwarded-For", "203.0.113.7");
        }
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    @Test
    void anHttpsRequestFromTheProxyIsSeenAsHttps() throws Exception {
        assertThat(apiDocs("https")).contains("\"url\":\"https://localhost\"");
    }

    @Test
    void withoutTheProxyHeadersTheRequestStaysHttp() throws Exception {
        assertThat(apiDocs(null)).contains("\"url\":\"http://localhost:" + port + "\"");
    }
}
