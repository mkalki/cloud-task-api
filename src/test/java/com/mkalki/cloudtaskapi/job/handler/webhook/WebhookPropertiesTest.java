package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.net.InetAddress;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookPropertiesTest {

    private static WebhookProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("cloudtask.webhook", WebhookProperties.class);
    }

    @Test
    void theDefaultsAreSecure() throws Exception {
        WebhookProperties defaults = bind(Map.of());

        assertThat(defaults.allowLoopback()).isFalse();
        assertThat(defaults.maxRedirects()).isEqualTo(3);
        assertThat(defaults.maxResponseBytes()).isEqualTo(1_048_576);
        assertThat(defaults.connectTimeoutMs()).isEqualTo(5_000);
        assertThat(defaults.readTimeoutMs()).isEqualTo(10_000);
        assertThat(defaults.totalTimeoutMs()).isEqualTo(30_000);

        AddressPolicy policy = new WebhookConfig().addressPolicy(defaults);
        assertThat(policy.isAllowed(InetAddress.getByName("127.0.0.1"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("::1"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("10.0.0.1"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("169.254.169.254"))).isFalse();
    }

    @Test
    void loopbackCanBeSwitchedOnButNothingElseOpens() throws Exception {
        WebhookProperties props = bind(Map.of("cloudtask.webhook.allow-loopback", "true"));
        AddressPolicy policy = new WebhookConfig().addressPolicy(props);

        assertThat(policy.isAllowed(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(policy.isAllowed(InetAddress.getByName("10.0.0.1"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("169.254.169.254"))).isFalse();
    }

    @Test
    void invalidValuesAreRejectedAtStartup() {
        assertThatThrownBy(() -> new WebhookProperties(false, 0, 1000, 1000, 1000, 3))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("timeouts");
        assertThatThrownBy(() -> new WebhookProperties(false, 1000, 1000, 1000, 0, 3))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-response-bytes");
        assertThatThrownBy(() -> new WebhookProperties(false, 1000, 1000, 1000, 1000, 11))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-redirects");
        assertThatThrownBy(() -> new WebhookProperties(false, 1000, 1000, 1000, 1000, -1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-redirects");
    }
}
