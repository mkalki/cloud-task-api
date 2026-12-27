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
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;

/**
 * The only gate for STOMP frames coming from a browser. Three rules, everything else is refused:
 * <ol>
 *   <li>CONNECT must carry {@code Authorization: Bearer <JWT>}, checked with the same {@link JwtService} as REST.
 *       The result is a {@link RealtimeUser} stored on the session.</li>
 *   <li>SUBSCRIBE is allowed to exactly two destinations: {@value #USER_DESTINATION} (every authenticated user;
 *       the broker maps it to the caller's own session, so there is no way to name another user) and
 *       {@value #ADMIN_DESTINATION} (administrators only). Any other destination, including the broker's internal
 *       per-session names, is refused.</li>
 *   <li>SEND is refused. Clients only listen; nothing in this application accepts messages from them.</li>
 * </ol>
 * Throwing makes Spring answer with a STOMP ERROR frame and close the WebSocket.
 *
 * <p>The token is checked on CONNECT only. A session that stays open past the token's expiry keeps receiving
 * events until it closes; the dashboard reconnects with the token it holds, which is then checked again.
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

    public StompAuthInterceptor(JwtService jwtService, UserDetailsService userDetailsService) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        StompCommand command = accessor == null ? null : accessor.getCommand();
        if (command == null) {
            return message;
        }

        switch (command) {
            case CONNECT, STOMP -> accessor.setUser(authenticate(accessor));
            case SUBSCRIBE -> authorizeSubscribe(accessor);
            case SEND -> throw reject("clients cannot send messages");
            default -> {
                // UNSUBSCRIBE, DISCONNECT, ACK and the like change nothing that needs a check.
            }
        }
        return message;
    }

    private RealtimeUser authenticate(StompHeaderAccessor accessor) {
        String header = accessor.getFirstNativeHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            throw reject("missing bearer token");
        }
        String token = header.substring(BEARER.length()).trim();

        try {
            UserDetails details = userDetailsService.loadUserByUsername(jwtService.extractUsername(token));
            if (!jwtService.isTokenValid(token, details) || !(details instanceof User user)) {
                throw reject("invalid token");
            }
            return new RealtimeUser(user.getId(), user.getRole() == Role.ADMIN);
        } catch (JwtException | IllegalArgumentException | UsernameNotFoundException e) {
            // The reason stays in the log: the client only learns that the token was refused.
            log.warn("stomp connect refused: {}", e.getMessage());
            throw reject("invalid token");
        }
    }

    private void authorizeSubscribe(StompHeaderAccessor accessor) {
        if (!(accessor.getUser() instanceof RealtimeUser user)) {
            throw reject("not authenticated");
        }
        String destination = accessor.getDestination();
        boolean allowed = USER_DESTINATION.equals(destination)
                || (ADMIN_DESTINATION.equals(destination) && user.admin());
        if (!allowed) {
            log.warn("stomp subscribe refused userId={} destination={}", user.userId(), destination);
            throw reject("subscription not allowed");
        }
    }

    private static MessageDeliveryException reject(String reason) {
        return new MessageDeliveryException(reason);
    }
}
