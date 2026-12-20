package com.mkalki.cloudtaskapi.job.handler.webhook;

import com.mkalki.cloudtaskapi.job.JobApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The default Spring configuration: strict address policy, and bad webhook payloads answered with 400. */
@SpringBootTest
@AutoConfigureMockMvc
class WebhookSubmitIntegrationTest extends JobApiTestSupport {

    @Autowired
    private AddressPolicy addressPolicy;

    @Autowired
    private WebhookProperties webhookProperties;

    private String submitWebhook(String token, String payload) throws Exception {
        return "{\"type\": \"http.webhook\", \"payload\": " + payload + "}";
    }

    @Test
    void theDefaultConfigurationForbidsPrivateTargets() throws Exception {
        assertThat(webhookProperties.allowLoopback()).isFalse();
        assertThat(addressPolicy.isAllowed(InetAddress.getByName("127.0.0.1"))).isFalse();
        assertThat(addressPolicy.isAllowed(InetAddress.getByName("::1"))).isFalse();
        assertThat(addressPolicy.isAllowed(InetAddress.getByName("10.0.0.1"))).isFalse();
        assertThat(addressPolicy.isAllowed(InetAddress.getByName("169.254.169.254"))).isFalse();
    }

    @Test
    void aValidWebhookJobIsAccepted() throws Exception {
        String token = registerAndLogin("webhook-ok");

        submit(token, submitWebhook(token, "{\"url\": \"https://hooks.example.com/x\", \"body\": {\"a\": 1}}"))
                .andExpect(status().isCreated());

        assertThat(jobCountFor(token)).isEqualTo(1);
    }

    @Test
    void privateAndForbiddenPayloadsAreRejectedWith400AndNothingIsStored() throws Exception {
        String token = registerAndLogin("webhook-bad");
        String[] payloads = {
                "{\"url\": \"http://127.0.0.1:8080/x\"}",
                "{\"url\": \"http://169.254.169.254/latest/meta-data/\"}",
                "{\"url\": \"http://[::1]/x\"}",
                "{\"url\": \"file:///etc/passwd\"}",
                "{\"url\": \"https://hooks.example.com/x\", \"headers\": {\"Host\": \"evil.example\"}}",
                "{\"url\": \"https://hooks.example.com/x\", \"method\": \"GET\", \"body\": \"x\"}",
                "{\"url\": \"https://hooks.example.com/x\", \"proxy\": \"http://evil\"}",
                "{}"
        };

        for (String payload : payloads) {
            submit(token, submitWebhook(token, payload)).andExpect(status().isBadRequest());
        }

        assertThat(jobCountFor(token)).isZero();
    }

    @Test
    void theErrorTextNamesTheProblemWithoutEchoingTheClientsValue() throws Exception {
        String token = registerAndLogin("webhook-msg");

        submit(token, submitWebhook(token, "{\"url\": \"ftp://secret-host-91.example.com/x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("http.webhook url must start with http:// or https://"));
    }

    @Test
    void theUnknownTypeMessageListsTheWebhookType() throws Exception {
        String token = registerAndLogin("webhook-types");

        submit(token, "{\"type\": \"no.such.type\"}")
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Unknown job type. Valid types: [demo.work, http.webhook, maintenance.cleanup, tasks.daily-digest]"));
    }
}
