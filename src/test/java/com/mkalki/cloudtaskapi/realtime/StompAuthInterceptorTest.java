package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.entity.User;
import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.scheduler.MutableClock;
import com.mkalki.cloudtaskapi.security.JwtService;
import io.jsonwebtoken.MalformedJwtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The rules of the STOMP gate, one frame at a time, without a server. */
class StompAuthInterceptorTest {

    private static final String SESSION = "session-1";
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant TOKEN_EXPIRY = NOW.plusSeconds(3600);

    private final JwtService jwtService = mock(JwtService.class);
    private final UserDetailsService userDetailsService = mock(UserDetailsService.class);
    private final WebSocketSessionGuard guard = new WebSocketSessionGuard(
            RealtimeTestProperties.defaults(), new MutableClock(NOW), mock(TaskScheduler.class));
    private final StompAuthInterceptor interceptor = new StompAuthInterceptor(jwtService, userDetailsService, guard);

    @BeforeEach
    void openSocket() {
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(SESSION);
        guard.opened(socket);
    }

    private static User user(long id, Role role) {
        User user = new User();
        user.setId(id);
        user.setUsername("user" + id);
        user.setRole(role);
        return user;
    }

    private static StompHeaderAccessor frame(StompCommand command) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(SESSION);
        accessor.setLeaveMutable(true);
        return accessor;
    }

    private StompHeaderAccessor connectFrame(String authorization) {
        StompHeaderAccessor accessor = frame(StompCommand.CONNECT);
        if (authorization != null) {
            accessor.addNativeHeader("Authorization", authorization);
        }
        return accessor;
    }

    private Message<?> message(StompHeaderAccessor accessor) {
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private StompHeaderAccessor subscribeFrame(String destination, RealtimeUser user) {
        StompHeaderAccessor accessor = frame(StompCommand.SUBSCRIBE);
        accessor.setSubscriptionId("sub-0");
        accessor.setDestination(destination);
        accessor.setUser(user);
        return accessor;
    }

    private void validToken(User user) {
        when(jwtService.extractUsername("good")).thenReturn(user.getUsername());
        when(userDetailsService.loadUserByUsername(user.getUsername())).thenReturn(user);
        when(jwtService.isTokenValid("good", user)).thenReturn(true);
        when(jwtService.extractExpiration("good")).thenReturn(Date.from(TOKEN_EXPIRY));
    }

    @Test
    void aValidTokenSetsTheSessionUserToTheUserIdWithTheirRole() {
        validToken(user(7, Role.USER));
        StompHeaderAccessor frame = connectFrame("Bearer good");

        interceptor.preSend(message(frame), null);

        assertThat(frame.getUser()).isEqualTo(new RealtimeUser(7, false));
        assertThat(frame.getUser().getName()).isEqualTo("7");
    }

    @Test
    void anAdminTokenMarksTheSessionUserAsAdmin() {
        validToken(user(1, Role.ADMIN));
        StompHeaderAccessor frame = connectFrame("Bearer good");

        interceptor.preSend(message(frame), null);

        assertThat(frame.getUser()).isEqualTo(new RealtimeUser(1, true));
    }

    @Test
    void aSecondConnectOnTheSameSocketIsRefused() {
        validToken(user(7, Role.USER));
        interceptor.preSend(message(connectFrame("Bearer good")), null);

        // Even with a valid token: a session never switches user (or gains admin) halfway.
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Bearer good")), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void aConnectOnASocketTheGuardDoesNotKnowIsRefused() {
        validToken(user(7, Role.USER));
        StompHeaderAccessor frame = connectFrame("Bearer good");
        frame.setSessionId("closed-or-unknown");

        assertThatThrownBy(() -> interceptor.preSend(message(frame), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void aMissingOrNonBearerHeaderIsRefused() {
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame(null)), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Basic abc")), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("good")), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("bearer good")), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void anInvalidTokenIsRefused() {
        when(jwtService.extractUsername("bad")).thenThrow(new MalformedJwtException("garbage"));

        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Bearer bad")), null))
                .isInstanceOf(MessageDeliveryException.class)
                .hasMessageNotContaining("garbage");
    }

    @Test
    void aTokenOfAnUnknownUserIsRefused() {
        when(jwtService.extractUsername("good")).thenReturn("ghost");
        when(userDetailsService.loadUserByUsername("ghost")).thenThrow(new UsernameNotFoundException("ghost"));

        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Bearer good")), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void aTokenThatFailsTheValidityCheckIsRefused() {
        User user = user(3, Role.USER);
        when(jwtService.extractUsername("good")).thenReturn(user.getUsername());
        when(userDetailsService.loadUserByUsername(user.getUsername())).thenReturn(user);
        when(jwtService.isTokenValid(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Bearer good")), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void everyUserMaySubscribeToTheirOwnQueue() {
        Message<?> frame = message(subscribeFrame(StompAuthInterceptor.USER_DESTINATION, new RealtimeUser(7, false)));

        assertThat(interceptor.preSend(frame, null)).isSameAs(frame);
    }

    @Test
    void onlyAdminsMaySubscribeToTheAdminTopic() {
        Message<?> admin = message(subscribeFrame(StompAuthInterceptor.ADMIN_DESTINATION, new RealtimeUser(1, true)));
        Message<?> plain = message(subscribeFrame(StompAuthInterceptor.ADMIN_DESTINATION, new RealtimeUser(7, false)));

        assertThat(interceptor.preSend(admin, null)).isSameAs(admin);
        assertThatThrownBy(() -> interceptor.preSend(plain, null)).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void anyOtherDestinationIsRefusedEvenForAnAdmin() {
        String[] destinations = {
                "/user/8/queue/job-events",
                "/user/queue/job-events/",
                "/USER/queue/job-events",
                "/user/queue/Job-Events",
                "/user/queue/job-events ",
                " /user/queue/job-events",
                "//user/queue/job-events",
                "/user/queue/./job-events",
                "/user/queue/job-events\n",
                "/user/queue/*",
                "/user/queue/**",
                "/user/**",
                "/user/queue/other",
                "/queue/job-events",
                "/queue/**",
                "/queue/job-events-userabc123",
                "/topic/admin/events/",
                "/topic/admin/events/x",
                "/TOPIC/admin/events",
                "/topic/admin/*",
                "/topic/**",
                "/topic/*/events",
                "/**",
                "/topic/anything",
                "/app/anything",
                "",
                null
        };
        for (String destination : destinations) {
            Message<?> frame = message(subscribeFrame(destination, new RealtimeUser(1, true)));
            assertThatThrownBy(() -> interceptor.preSend(frame, null))
                    .as(String.valueOf(destination))
                    .isInstanceOf(MessageDeliveryException.class);
        }
    }

    @Test
    void aSubscribeWithoutAnAuthenticatedSessionIsRefused() {
        Message<?> frame = message(subscribeFrame(StompAuthInterceptor.USER_DESTINATION, null));

        assertThatThrownBy(() -> interceptor.preSend(frame, null)).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void anUnsubscribeWithoutAnAuthenticatedSessionIsRefused() {
        StompHeaderAccessor accessor = frame(StompCommand.UNSUBSCRIBE);
        accessor.setSubscriptionId("sub-0");

        assertThatThrownBy(() -> interceptor.preSend(message(accessor), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void sendAndTheOtherClientCommandsAreRefusedEvenForAnAdmin() {
        StompCommand[] refused = {
                StompCommand.SEND, StompCommand.ACK, StompCommand.NACK,
                StompCommand.BEGIN, StompCommand.COMMIT, StompCommand.ABORT
        };
        for (String destination : new String[]{"/app/anything", "/topic/admin/events", "/user/8/queue/job-events"}) {
            for (StompCommand command : refused) {
                StompHeaderAccessor accessor = frame(command);
                accessor.setDestination(destination);
                accessor.setUser(new RealtimeUser(7, true));
                assertThatThrownBy(() -> interceptor.preSend(message(accessor), null))
                        .as(command + " " + destination)
                        .isInstanceOf(MessageDeliveryException.class);
            }
        }
    }

    @Test
    void heartbeatsAndDisconnectPassThrough() {
        Message<?> heartbeat = message(StompHeaderAccessor.createForHeartbeat());
        Message<?> disconnect = message(frame(StompCommand.DISCONNECT));

        assertThat(interceptor.preSend(heartbeat, null)).isSameAs(heartbeat);
        assertThat(interceptor.preSend(disconnect, null)).isSameAs(disconnect);
    }
}
