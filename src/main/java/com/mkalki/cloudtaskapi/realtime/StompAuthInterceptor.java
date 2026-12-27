package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.entity.User;
import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.security.JwtService;
import io.jsonwebtoken.JwtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * The only gate for STOMP frames coming from a browser. It is an allowlist of commands; everything else is refused:
 * <ol>
 *   <li>CONNECT (or STOMP) must carry {@code Authorization: Bearer <JWT>}, checked with the same {@link JwtService}
 *       as REST. The result is a {@link RealtimeUser} stored on the session, and the token's expiry is handed to
 *       {@link WebSocketSessionGuard}, which closes the socket when it passes. A second CONNECT on the same socket is
 *       refused, so a session never changes user.</li>
 *   <li>SUBSCRIBE is allowed to exactly two destinations, compared as plain strings (no patterns, no case folding,
 *       no trailing slash): {@value #USER_DESTINATION} (every authenticated user; the broker maps it to the caller's
 *       own session, so there is no way to name another user) and {@value #ADMIN_DESTINATION} (administrators
 *       only).</li>
 *   <li>UNSUBSCRIBE needs an authenticated session; DISCONNECT and heart-beats always pass.</li>
 *   <li>SEND, ACK, NACK, BEGIN, COMMIT and ABORT are refused. Clients only listen.</li>
 * </ol>
 * Throwing makes Spring answer with a STOMP ERROR frame and close the WebSocket.
 */
@Component
@Profile("api")
public class StompAuthInterceptor implements ChannelInterceptor {

    public static final String USER_DESTINATION = "/user/queue/job-events";
    public static final String ADMIN_DESTINATION = "/topic/admin/events";

    private static final Logger log = LoggerFactory.getLogger(StompAuthInterceptor.class);
    private static final String BEARER = "Bearer ";

    private final JwtService jwtService;
    private final UserDetailsService userDetailsService;
    private final WebSocketSessionGuard sessionGuard;

    public StompAuthInterceptor(
            JwtService jwtService,
            UserDetailsService userDetailsService,
            WebSocketSessionGuard sessionGuard
    ) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.sessionGuard = sessionGuard;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) {
            // Every frame decoded from a client has STOMP headers; this message did not come from a client.
            return message;
        }
        StompCommand command = accessor.getCommand();
        if (command == null) {
            if (accessor.getMessageType() == SimpMessageType.HEARTBEAT) {
                return message;
            }
            throw reject("frame not allowed");
        }

        switch (command) {
            case CONNECT, STOMP -> connect(accessor);
            case SUBSCRIBE -> authorizeSubscribe(accessor);
            case UNSUBSCRIBE -> requireUser(accessor);
            case DISCONNECT -> {
                // Always allowed: closing is harmless, and Spring sends one itself when a socket drops.
            }
            default -> throw reject("command not allowed");
        }
        return message;
    }

    private void connect(StompHeaderAccessor accessor) {
        String header = accessor.getFirstNativeHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            throw reject("missing bearer token");
        }
        String token = header.substring(BEARER.length()).trim();

        RealtimeUser user;
        Instant expiresAt;
        try {
            UserDetails details = userDetailsService.loadUserByUsername(jwtService.extractUsername(token));
            if (!jwtService.isTokenValid(token, details) || !(details instanceof User account)) {
                throw reject("invalid token");
            }
            user = new RealtimeUser(account.getId(), account.getRole() == Role.ADMIN);
            expiresAt = jwtService.extractExpiration(token).toInstant();
        } catch (JwtException | IllegalArgumentException | UsernameNotFoundException e) {
            // The reason stays in the log: the client only learns that the token was refused.
            log.warn("stomp connect refused: {}", e.getMessage());
            throw reject("invalid token");
        }

        if (!sessionGuard.authenticated(accessor.getSessionId(), expiresAt)) {
            log.warn("stomp connect refused userId={}: socket already connected or unknown", user.userId());
            throw reject("already connected");
        }
        accessor.setUser(user);
    }

    private void authorizeSubscribe(StompHeaderAccessor accessor) {
        RealtimeUser user = requireUser(accessor);
        String destination = accessor.getDestination();
        boolean allowed = USER_DESTINATION.equals(destination)
                || (ADMIN_DESTINATION.equals(destination) && user.admin());
        if (!allowed) {
            // The destination comes from the client and STOMP escapes can put line breaks in it: keep them out of the log.
            String printable = destination == null ? null : destination.replaceAll("\\p{Cntrl}", "_");
            log.warn("stomp subscribe refused userId={} destination={}", user.userId(), printable);
            throw reject("subscription not allowed");
        }
    }

    private static RealtimeUser requireUser(StompHeaderAccessor accessor) {
        if (!(accessor.getUser() instanceof RealtimeUser user)) {
            throw reject("not authenticated");
        }
        return user;
    }

    private static MessageDeliveryException reject(String reason) {
        return new MessageDeliveryException(reason);
    }
}
