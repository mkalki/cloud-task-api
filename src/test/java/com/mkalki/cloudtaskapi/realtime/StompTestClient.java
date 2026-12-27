package com.mkalki.cloudtaskapi.realtime;

import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A real STOMP client for the tests. {@link #connected} completes when the server accepts the CONNECT, and
 * {@link #refused} completes with a reason when the server answers with an ERROR frame or the connection drops.
 * Every message received on a subscription is kept in {@link #received}.
 */
final class StompTestClient implements AutoCloseable {

    final CompletableFuture<StompSession> connected = new CompletableFuture<>();
    final CompletableFuture<String> refused = new CompletableFuture<>();
    final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();

    private final WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());

    /** @param token null to send no Authorization header at all */
    static StompTestClient connect(int port, String token) {
        StompTestClient result = new StompTestClient();
        result.client.setMessageConverter(new MappingJackson2MessageConverter());

        StompHeaders connectHeaders = new StompHeaders();
        // This client has no scheduler to send heart-beats with, so it asks for none (the server offers 10 s).
        connectHeaders.setHeartbeat(new long[]{0, 0});
        if (token != null) {
            connectHeaders.add("Authorization", "Bearer " + token);
        }
        result.client.connectAsync("ws://localhost:" + port + "/ws", new WebSocketHttpHeaders(), connectHeaders,
                new StompSessionHandlerAdapter() {
                    @Override
                    public void afterConnected(StompSession session, StompHeaders headers) {
                        result.connected.complete(session);
                    }

                    @Override
                    public void handleFrame(StompHeaders headers, Object payload) {
                        // The only frame a session handler gets is ERROR; MESSAGE goes to the subscription.
                        result.refused.complete("ERROR frame: " + headers.getFirst("message"));
                    }

                    @Override
                    public void handleException(
                            StompSession session, org.springframework.messaging.simp.stomp.StompCommand command,
                            StompHeaders headers, byte[] payload, Throwable exception) {
                        result.refused.complete("exception: " + exception);
                    }

                    @Override
                    public void handleTransportError(StompSession session, Throwable exception) {
                        result.refused.complete("transport: " + exception);
                    }
                }).exceptionally(error -> {
                    result.refused.complete("connect failed: " + error);
                    return null;
                });
        return result;
    }

    StompSession.Subscription subscribe(String destination) {
        return connected.join().subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return Map.class;
            }

            @Override
            @SuppressWarnings("unchecked")
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((Map<String, Object>) payload);
            }
        });
    }

    boolean receivedJob(String jobId, String status) {
        return received.stream().anyMatch(event ->
                jobId.equals(event.get("jobId")) && status.equals(event.get("status")));
    }

    long countFor(String jobId) {
        return received.stream().filter(event -> jobId.equals(event.get("jobId"))).count();
    }

    boolean receivedAnythingFor(String jobId) {
        return received.stream().anyMatch(event -> jobId.equals(event.get("jobId")));
    }

    @Override
    public void close() {
        StompSession session = connected.getNow(null);
        if (session != null && session.isConnected()) {
            session.disconnect();
        }
        client.stop();
    }
}
