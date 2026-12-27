package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.scheduler.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The socket deadlines, with a clock the test moves by hand. */
class WebSocketSessionGuardTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final MutableClock clock = new MutableClock(NOW);
    private final WebSocketSessionGuard guard = new WebSocketSessionGuard(
            RealtimeTestProperties.with(CONNECT_TIMEOUT, 2), clock, mock(TaskScheduler.class));

    private static WebSocketSession socket(String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        return session;
    }

    @Test
    void aSocketWithoutConnectIsClosedAtTheConnectTimeoutAndNotBefore() throws Exception {
        WebSocketSession silent = socket("a");
        guard.opened(silent);

        clock.advance(CONNECT_TIMEOUT.minusMillis(1));
        guard.closeOverdueSessions();
        verify(silent, never()).close(any());

        clock.advance(Duration.ofMillis(1));
        guard.closeOverdueSessions();
        verify(silent).close(WebSocketSessionGuard.CONNECT_TIMEOUT);
        assertThat(guard.openCount()).isZero();
    }

    @Test
    void anAuthenticatedSocketIsClosedWithCode4001WhenItsTokenExpires() throws Exception {
        WebSocketSession socket = socket("a");
        guard.opened(socket);
        assertThat(guard.authenticated("a", NOW.plusSeconds(60))).isTrue();

        // Past the connect timeout, but authenticated: stays open.
        clock.advance(Duration.ofSeconds(59));
        guard.closeOverdueSessions();
        verify(socket, never()).close(any());

        clock.advance(Duration.ofSeconds(1));
        guard.closeOverdueSessions();
        verify(socket).close(WebSocketSessionGuard.TOKEN_EXPIRED);
        assertThat(WebSocketSessionGuard.TOKEN_EXPIRED.getCode()).isEqualTo(4001);
    }

    @Test
    void aSocketAuthenticatesOnceOnly() {
        guard.opened(socket("a"));

        assertThat(guard.authenticated("a", NOW.plusSeconds(60))).isTrue();
        assertThat(guard.authenticated("a", NOW.plusSeconds(3600))).isFalse();
        assertThat(guard.authenticated("unknown", NOW.plusSeconds(60))).isFalse();
        assertThat(guard.authenticated(null, NOW.plusSeconds(60))).isFalse();
    }

    @Test
    void newSocketsAreClosedAtOnceWhileTooManyWaitForConnect() throws Exception {
        guard.opened(socket("a"));
        guard.opened(socket("b"));
        WebSocketSession third = socket("c");

        guard.opened(third);

        verify(third).close(WebSocketSessionGuard.TOO_MANY_PENDING);
        assertThat(guard.openCount()).isEqualTo(2);
    }

    @Test
    void authenticatedSocketsDoNotCountAgainstThePendingCap() throws Exception {
        guard.opened(socket("a"));
        guard.opened(socket("b"));
        guard.authenticated("a", NOW.plusSeconds(60));
        WebSocketSession third = socket("c");

        guard.opened(third);

        verify(third, never()).close(any());
        assertThat(guard.openCount()).isEqualTo(3);
    }

    @Test
    void aClosedSocketIsForgotten() {
        guard.opened(socket("a"));

        guard.closed("a");

        assertThat(guard.openCount()).isZero();
        assertThat(guard.authenticated("a", NOW.plusSeconds(60))).isFalse();
    }

    @Test
    void aFailingCloseDoesNotStopTheCheckOfTheOtherSockets() throws Exception {
        WebSocketSession broken = socket("a");
        doThrow(new IOException("already gone")).when(broken).close(any());
        WebSocketSession other = socket("b");
        guard.opened(broken);
        guard.opened(other);

        clock.advance(CONNECT_TIMEOUT);
        guard.closeOverdueSessions();

        verify(other).close(WebSocketSessionGuard.CONNECT_TIMEOUT);
        assertThat(guard.openCount()).isZero();
    }
}
