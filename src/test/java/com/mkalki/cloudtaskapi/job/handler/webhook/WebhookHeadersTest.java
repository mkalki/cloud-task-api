package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookHeadersTest {

    @ParameterizedTest
    @ValueSource(strings = {"Accept", "content-type", "CONTENT-TYPE", "User-Agent", "Authorization",
            "X-Request-Id", "X-Webhook-Signature", "X-Api-Key"})
    void allowlistedHeadersPassInAnyCase(String name) {
        assertThatCode(() -> WebhookHeaders.check(name, "value")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Host", "host", "Cookie", "Proxy-Authorization", "X-Forwarded-For", "X-Forwarded-Host",
            "Transfer-Encoding", "Content-Length", "Connection", "Expect", "Upgrade", "X-Anything-Else", ""})
    void everyOtherHeaderIsRefused(String name) {
        assertThatThrownBy(() -> WebhookHeaders.check(name, "value"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Allowed headers");
    }

    @Test
    void aNullNameOrValueIsRefused() {
        assertThatThrownBy(() -> WebhookHeaders.check(null, "v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookHeaders.check("Accept", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\r\nHost: evil", "a\nb", "a\rb", "a\u0000b", "a\u007Fb"})
    void valuesWithLineBreaksOrControlCharactersAreRefused(String value) {
        assertThatThrownBy(() -> WebhookHeaders.check("X-Request-Id", value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line breaks");
    }

    @Test
    void aTabIsAllowedAndTheLengthLimitIsExact() {
        assertThatCode(() -> WebhookHeaders.check("Accept", "a	b")).doesNotThrowAnyException();
        assertThatCode(() -> WebhookHeaders.check("Accept", "x".repeat(WebhookHeaders.MAX_VALUE_LENGTH)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> WebhookHeaders.check("Accept", "x".repeat(WebhookHeaders.MAX_VALUE_LENGTH + 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theMessageNeverEchoesTheClientsHeaderName() {
        assertThatThrownBy(() -> WebhookHeaders.check("X-Evil-script", "v"))
                .hasMessageNotContaining("script");
    }

    @Test
    void theAllowlistDoesNotContainHostOrCookie() {
        assertThat(WebhookHeaders.ALLOWED).doesNotContain("host", "cookie", "content-length", "transfer-encoding");
    }
}
