package com.mkalki.cloudtaskapi.realtime;

import com.mkalki.cloudtaskapi.entity.User;
import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.security.JwtService;
import io.jsonwebtoken.MalformedJwtException;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The rules of the STOMP gate, one frame at a time, without a server. */
class StompAuthInterceptorTest {

    private final JwtService jwtService = mock(JwtService.class);
    private final UserDetailsService userDetailsService = mock(UserDetailsService.class);
    private final StompAuthInterceptor interceptor = new StompAuthInterceptor(jwtService, userDetailsService);

    private static User user(long id, Role role) {
        User user = new User();
        user.setId(id);
        user.setUsername("user" + id);
        user.setRole(role);
        return user;
    }

    private StompHeaderAccessor connectFrame(String authorization) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        if (authorization != null) {
            accessor.addNativeHeader("Authorization", authorization);
        }
        accessor.setLeaveMutable(true);
        return accessor;
    }

    private Message<?> message(StompHeaderAccessor accessor) {
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private StompHeaderAccessor subscribeFrame(String destination, RealtimeUser user) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        accessor.setSubscriptionId("sub-0");
        accessor.setDestination(destination);
        accessor.setUser(user);
        accessor.setLeaveMutable(true);
        return accessor;
    }

    private void validToken(User user) {
        when(jwtService.extractUsername("good")).thenReturn(user.getUsername());
        when(userDetailsService.loadUserByUsername(user.getUsername())).thenReturn(user);
        when(jwtService.isTokenValid("good", user)).thenReturn(true);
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
    void aMissingOrNonBearerHeaderIsRefused() {
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame(null)), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("Basic abc")), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(message(connectFrame("good")), null))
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
                "/user/queue/other",
                "/queue/job-events",
                "/queue/job-events-userabc123",
                "/topic/admin/events/x",
                "/topic/anything",
                "/app/anything",
                ""
        };
        for (String destination : destinations) {
            Message<?> frame = message(subscribeFrame(destination, new RealtimeUser(1, true)));
            assertThatThrownBy(() -> interceptor.preSend(frame, null))
                    .as(destination)
                    .isInstanceOf(MessageDeliveryException.class);
        }
    }

    @Test
    void aSubscribeWithoutAnAuthenticatedSessionIsRefused() {
        Message<?> frame = message(subscribeFrame(StompAuthInterceptor.USER_DESTINATION, null));

        assertThatThrownBy(() -> interceptor.preSend(frame, null)).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void sendingIsRefused() {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SEND);
        accessor.setDestination("/user/8/queue/job-events");
        accessor.setUser(new RealtimeUser(7, true));
        accessor.setLeaveMutable(true);

        assertThatThrownBy(() -> interceptor.preSend(message(accessor), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void disconnectPassesThrough() {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.DISCONNECT);
        accessor.setLeaveMutable(true);
        Message<?> frame = message(accessor);

        assertThat(interceptor.preSend(frame, null)).isSameAs(frame);
    }
}
