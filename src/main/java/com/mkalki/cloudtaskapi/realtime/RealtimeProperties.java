package com.mkalki.cloudtaskapi.realtime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Settings under cloudtask.realtime.* (API role). The /ws handshake needs no token, so these limits decide how much
 * an anonymous client can hold open before its CONNECT is checked.
 *
 * @param allowedOrigins       origins allowed to open /ws from a browser; empty means the page's own origin only
 * @param connectTimeout       a socket that has not sent an accepted CONNECT by then is closed
 * @param maxPendingSessions   most sockets per API instance that are open but not yet authenticated
 * @param sessionCheckInterval how often open sockets are checked for a missed CONNECT or an expired token
 * @param heartbeat            STOMP heart-beat the broker offers in both directions (clients may ask for 0 = none)
 * @param maxMessageBytes      largest STOMP frame a client may send (CONNECT with a JWT is well under 1 KB)
 * @param sendBufferBytes      most bytes buffered for one slow client before its socket is closed
 * @param sendTimeLimit        longest a single send to one client may take before its socket is closed
 */
@ConfigurationProperties(prefix = "cloudtask.realtime")
public record RealtimeProperties(
        List<String> allowedOrigins,
        @DefaultValue("10s") Duration connectTimeout,
        @DefaultValue("100") int maxPendingSessions,
        @DefaultValue("5s") Duration sessionCheckInterval,
        @DefaultValue("10s") Duration heartbeat,
        @DefaultValue("8192") int maxMessageBytes,
        @DefaultValue("262144") int sendBufferBytes,
        @DefaultValue("10s") Duration sendTimeLimit
) {

    public RealtimeProperties {
        // "allowed-origins=" (empty) must mean "none listed", not one origin called "".
        allowedOrigins = allowedOrigins == null ? List.of()
                : allowedOrigins.stream().map(String::trim).filter(origin -> !origin.isEmpty()).toList();
        requirePositive(connectTimeout, "connect-timeout");
        requirePositive(sessionCheckInterval, "session-check-interval");
        requirePositive(heartbeat, "heartbeat");
        requirePositive(sendTimeLimit, "send-time-limit");
        if (maxPendingSessions < 1 || maxMessageBytes < 1 || sendBufferBytes < 1) {
            throw new IllegalArgumentException(
                    "cloudtask.realtime.max-pending-sessions, max-message-bytes and send-buffer-bytes must be positive");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("cloudtask.realtime." + name + " must be positive");
        }
    }
}
