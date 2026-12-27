package com.mkalki.cloudtaskapi.realtime;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A source check of static/dashboard.html for the rules that keep it safe. It cannot prove the page is safe, but it
 * fails as soon as someone reaches for one of the APIs that would break a rule.
 */
class DashboardPageTest {

    private static String page() throws Exception {
        return new ClassPathResource("static/dashboard.html").getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void serverDataIsNeverInsertedAsHtml() throws Exception {
        assertThat(page()).doesNotContain("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(");
    }

    @Test
    void theTokenIsNeverStoredOrPutInAUrl() throws Exception {
        String page = page();
        assertThat(page).doesNotContain("localStorage", "sessionStorage", "document.cookie");
        assertThat(page).doesNotContainPattern("[?&](access_?)?token=");
        // The WebSocket URL is the bare endpoint; the token goes in the CONNECT frame.
        assertThat(page).contains("location.host + \"/ws\")");
    }

    @Test
    void itReconnectsWithBackoffAndHandlesTokenExpiry() throws Exception {
        String page = page();
        assertThat(page).contains("function scheduleRetry()", "Math.random()", "TOKEN_EXPIRED_CLOSE_CODE = 4001");
        assertThat(page).contains(String.valueOf(WebSocketSessionGuard.TOKEN_EXPIRED_CODE));
    }
}
