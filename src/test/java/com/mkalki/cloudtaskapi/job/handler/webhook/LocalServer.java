package com.mkalki.cloudtaskapi.job.handler.webhook;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** A small HTTP server on 127.0.0.1 that records every request it gets. Register exact, non-overlapping paths. */
final class LocalServer implements AutoCloseable {

    record Seen(String method, String path, Map<String, String> headers, String body) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    LocalServer() throws IOException {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        server.setExecutor(executor);
    }

    LocalServer start() {
        server.start();
        return this;
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url(String path) {
        return "http://127.0.0.1:" + port() + path;
    }

    List<Seen> seen() {
        return seen;
    }

    Seen last() {
        return seen.get(seen.size() - 1);
    }

    long hits(String path) {
        return seen.stream().filter(s -> s.path().equals(path)).count();
    }

    /** Answers with the status and an optional text body (null means no body). */
    void respond(String path, int status, String body) {
        register(path, exchange -> {
            if (body == null) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        });
    }

    void redirect(String path, int status, String location) {
        register(path, exchange -> {
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(status, -1);
        });
    }

    /** Never answers until the server is closed. */
    void hang(String path) {
        register(path, exchange -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Answers 200 with totalBytes of zeros, either with a Content-Length or chunked. */
    void flood(String path, int totalBytes, boolean declareLength) {
        register(path, exchange -> {
            exchange.sendResponseHeaders(200, declareLength ? totalBytes : 0);
            byte[] chunk = new byte[8192];
            OutputStream out = exchange.getResponseBody();
            for (int sent = 0; sent < totalBytes; sent += chunk.length) {
                out.write(chunk, 0, Math.min(chunk.length, totalBytes - sent));
            }
        });
    }

    private void register(String path, HttpHandler handler) {
        server.createContext(path, exchange -> handle(exchange, handler));
    }

    private void handle(HttpExchange exchange, HttpHandler handler) {
        try {
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new HashMap<>();
            exchange.getRequestHeaders().forEach(
                    (name, values) -> headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
            seen.add(new Seen(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    headers,
                    new String(requestBody, StandardCharsets.UTF_8)));
            handler.handle(exchange);
        } catch (IOException e) {
            // The client may have hung up on purpose (size cap, timeout).
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
        executor.shutdownNow();
    }
}
