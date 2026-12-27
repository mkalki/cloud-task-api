package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.StompWebSocketEndpointRegistration;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.util.List;

/**
 * STOMP over WebSocket at {@code /ws}, API role only (a worker or scheduler JVM has no browsers to serve).
 * The broker is Spring's in-memory one: each API instance knows only its own sessions, which is enough because every
 * instance also listens to Redis and forwards the events of the users connected to it.
 *
 * <p>What protects the open handshake (cloudtask.realtime.*, see {@link RealtimeProperties}):
 * <ul>
 *   <li>Origins: the page's own origin only, unless {@code allowed-origins} lists others. Another site cannot open
 *       the socket from a visitor's browser.</li>
 *   <li>Frame size, send buffer and send time limits, so one client can neither send huge frames nor make the server
 *       buffer without end for it.</li>
 *   <li>{@link WebSocketSessionGuard}: a deadline for CONNECT, a cap on unauthenticated sockets, close on token
 *       expiry.</li>
 *   <li>No application destination prefix: nothing a client sends is routed to a controller, and
 *       {@link StompAuthInterceptor} refuses SEND anyway.</li>
 * </ul>
 * STOMP heart-beats run on the broker's own {@code messageBrokerTaskScheduler}; the job timers have their own pool
 * (SchedulerRoleConfig), so neither can hold up the other.
 */
@Configuration
@Profile("api")
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final StompAuthInterceptor authInterceptor;
    private final WebSocketSessionGuard sessionGuard;
    private final RealtimeProperties properties;
    private final ObjectMapper objectMapper;
    private final TaskScheduler brokerScheduler;

    /** {@code @Lazy}: the broker scheduler is defined by the configuration that reads this class (see Spring docs). */
    public WebSocketConfig(
            StompAuthInterceptor authInterceptor,
            WebSocketSessionGuard sessionGuard,
            RealtimeProperties properties,
            ObjectMapper objectMapper,
            @Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler brokerScheduler
    ) {
        this.authInterceptor = authInterceptor;
        this.sessionGuard = sessionGuard;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.brokerScheduler = brokerScheduler;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        StompWebSocketEndpointRegistration endpoint = registry.addEndpoint("/ws");
        // Without this call Spring still checks the Origin header and accepts the same origin only.
        if (!properties.allowedOrigins().isEmpty()) {
            endpoint.setAllowedOrigins(properties.allowedOrigins().toArray(String[]::new));
        }
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        long heartbeatMs = properties.heartbeat().toMillis();
        // /queue/* carries the per-user messages (the /user prefix is rewritten to a per-session name), /topic/* the admin ones.
        registry.enableSimpleBroker("/queue", "/topic")
                .setTaskScheduler(brokerScheduler)
                .setHeartbeatValue(new long[]{heartbeatMs, heartbeatMs});
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration
                .setMessageSizeLimit(properties.maxMessageBytes())
                .setSendBufferSizeLimit(properties.sendBufferBytes())
                .setSendTimeLimit((int) properties.sendTimeLimit().toMillis())
                .addDecoratorFactory(GuardedHandler.factory(sessionGuard));
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(authInterceptor);
    }

    /** The application's own ObjectMapper, so timestamps are written as ISO-8601 strings like in the REST API. */
    @Override
    public boolean configureMessageConverters(List<MessageConverter> messageConverters) {
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.setObjectMapper(objectMapper);
        messageConverters.add(converter);
        return false;
    }

    /** Tells the guard about every socket that opens and closes. */
    private static final class GuardedHandler extends WebSocketHandlerDecorator {

        private final WebSocketSessionGuard guard;

        private GuardedHandler(WebSocketHandler delegate, WebSocketSessionGuard guard) {
            super(delegate);
            this.guard = guard;
        }

        static WebSocketHandlerDecoratorFactory factory(WebSocketSessionGuard guard) {
            return handler -> new GuardedHandler(handler, guard);
        }

        @Override
        public void afterConnectionEstablished(WebSocketSession session) throws Exception {
            // Spring registers the session first, so a close by the guard is cleaned up like any other close.
            super.afterConnectionEstablished(session);
            guard.opened(session);
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) throws Exception {
            guard.closed(session.getId());
            super.afterConnectionClosed(session, closeStatus);
        }
    }
}
