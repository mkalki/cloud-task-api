package com.mkalki.cloudtaskapi.realtime;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the open WebSockets of this API instance in check. The /ws handshake is open to anyone (a browser cannot
 * send a token on it), so a socket starts unauthenticated and becomes authenticated when its STOMP CONNECT passes
 * {@link StompAuthInterceptor}. This class closes:
 * <ul>
 *   <li>a new socket at once when {@code max-pending-sessions} sockets are already waiting for their CONNECT;</li>
 *   <li>a socket that has not authenticated within {@code connect-timeout};</li>
 *   <li>an authenticated socket when its JWT expires, with close code {@value #TOKEN_EXPIRED_CODE}, so the
 *       dashboard knows to ask for a new token instead of reconnecting with the old one.</li>
 * </ul>
 * The checks run every {@code session-check-interval} on the WebSocket broker's own scheduler, so a socket can live
 * up to one interval past its deadline. The pending cap is approximate: two handshakes at the same moment can both
 * pass the count.
 *
 * <p>The STOMP session id is the WebSocket session id, which is how the interceptor finds the socket here.
 */
@Component
@Profile("api")
public class WebSocketSessionGuard {

    public static final int TOKEN_EXPIRED_CODE = 4001;
    static final CloseStatus TOKEN_EXPIRED = new CloseStatus(TOKEN_EXPIRED_CODE, "token expired");
    static final CloseStatus CONNECT_TIMEOUT = CloseStatus.POLICY_VIOLATION.withReason("no CONNECT in time");
    static final CloseStatus TOO_MANY_PENDING = CloseStatus.SERVICE_OVERLOAD.withReason("too many pending sockets");

    private static final Logger log = LoggerFactory.getLogger(WebSocketSessionGuard.class);

    private final Map<String, TrackedSession> sessions = new ConcurrentHashMap<>();
    private final RealtimeProperties properties;
    private final Clock clock;
    private final TaskScheduler brokerScheduler;
    private ScheduledFuture<?> checkTask;

    /**
     * {@code @Lazy}: the broker scheduler is created by the same Spring configuration that reads
     * {@link WebSocketConfig}, which needs this bean. A lazy proxy breaks that cycle; it is resolved on first use.
     */
    public WebSocketSessionGuard(
            RealtimeProperties properties,
            Clock clock,
            @Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler brokerScheduler
    ) {
        this.properties = properties;
        this.clock = clock;
        this.brokerScheduler = brokerScheduler;
    }

    @EventListener(ApplicationReadyEvent.class)
    void startChecking() {
        checkTask = brokerScheduler.scheduleWithFixedDelay(this::closeOverdueSessions, properties.sessionCheckInterval());
    }

    @PreDestroy
    void stopChecking() {
        if (checkTask != null) {
            checkTask.cancel(false);
        }
    }

    /** A WebSocket was opened. Called before any STOMP frame of it is read. */
    void opened(WebSocketSession session) {
        if (pendingCount() >= properties.maxPendingSessions()) {
            log.warn("websocket refused: {} sockets already wait for CONNECT", properties.maxPendingSessions());
            close(session, TOO_MANY_PENDING);
            return;
        }
        sessions.put(session.getId(), new TrackedSession(session, clock.instant()));
    }

    void closed(String sessionId) {
        sessions.remove(sessionId);
    }

    /**
     * The CONNECT of this socket passed the token check. Returns false if the socket is unknown or already
     * authenticated: one CONNECT per socket, so a session cannot switch to another user's token halfway.
     */
    public boolean authenticated(String sessionId, Instant tokenExpiresAt) {
        TrackedSession tracked = sessionId == null ? null : sessions.get(sessionId);
        return tracked != null && tracked.tokenExpiresAt.compareAndSet(null, tokenExpiresAt);
    }

    /** One check over every open socket of this instance. Public for tests, which call it with a moved clock. */
    public void closeOverdueSessions() {
        Instant now = clock.instant();
        for (TrackedSession tracked : sessions.values()) {
            Instant expiresAt = tracked.tokenExpiresAt.get();
            if (expiresAt == null && !now.isBefore(tracked.openedAt.plus(properties.connectTimeout()))) {
                close(tracked.session, CONNECT_TIMEOUT);
            } else if (expiresAt != null && !now.isBefore(expiresAt)) {
                close(tracked.session, TOKEN_EXPIRED);
            }
        }
    }

    int openCount() {
        return sessions.size();
    }

    private long pendingCount() {
        return sessions.values().stream().filter(tracked -> tracked.tokenExpiresAt.get() == null).count();
    }

    private void close(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        log.debug("closing websocket sessionId={} reason={}", session.getId(), status.getReason());
        try {
            session.close(status);
        } catch (IOException | RuntimeException e) {
            log.debug("could not close websocket sessionId={}: {}", session.getId(), e.toString());
        }
    }

    private static final class TrackedSession {
        private final WebSocketSession session;
        private final Instant openedAt;
        /** Null until the CONNECT passed; set once. */
        private final AtomicReference<Instant> tokenExpiresAt = new AtomicReference<>();

        private TrackedSession(WebSocketSession session, Instant openedAt) {
            this.session = session;
            this.openedAt = openedAt;
        }
    }
}
