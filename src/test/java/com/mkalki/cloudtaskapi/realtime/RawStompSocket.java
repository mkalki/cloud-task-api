package com.mkalki.cloudtaskapi.realtime;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * A bare WebSocket that sends hand-written STOMP frames, for the tricks a well-behaved STOMP client never tries:
 * frames before CONNECT, a second CONNECT, duplicate headers, oversized frames, silence. Every text frame from the
 * server is kept in {@link #frames}; {@link #closed} completes with the server's close status.
 */
final class RawStompSocket implements AutoCloseable {

    final List<String> frames = new CopyOnWriteArrayList<>();
    final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
    private WebSocketSession session;

    static RawStompSocket open(int port) throws Exception {
        return open(port, null);
    }

    /** @param origin the Origin header of the handshake, or null to send none (like a non-browser client) */
    static RawStompSocket open(int port, String origin) throws Exception {
        RawStompSocket socket = new RawStompSocket();
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        if (origin != null) {
            headers.setOrigin(origin);
        }
        TextWebSocketHandler handler = new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                socket.frames.add(message.getPayload());
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
                socket.closed.complete(status);
            }
        };
        socket.session = new StandardWebSocketClient()
                .execute(handler, headers, URI.create("ws://localhost:" + port + "/ws"))
                .get(10, TimeUnit.SECONDS);
        return socket;
    }

    /** A STOMP frame: the command, one "name:value" line per header, a blank line, the body and a NUL. */
    static String frame(String command, String... headerLines) {
        StringBuilder text = new StringBuilder(command).append('\n');
        for (String line : headerLines) {
            text.append(line).append('\n');
        }
        return text.append('\n').append('\0').toString();
    }

    static String connectFrame(String token) {
        return frame("CONNECT", "accept-version:1.2", "heart-beat:0,0", "Authorization:Bearer " + token);
    }

    synchronized void send(String text) throws IOException {
        session.sendMessage(new TextMessage(text));
    }

    boolean received(String command) {
        return frames.stream().anyMatch(frame -> frame.startsWith(command + "\n"));
    }

    @Override
    public void close() throws IOException {
        if (session.isOpen()) {
            session.close();
        }
    }
}
