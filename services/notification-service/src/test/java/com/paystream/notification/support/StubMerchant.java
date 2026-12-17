package com.paystream.notification.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * A merchant's webhook receiver on 127.0.0.1, programmable per path: status code, delay, a
 * redirect. Records every request it gets (headers lower-cased, raw body).
 */
public final class StubMerchant implements AutoCloseable {

    public record Received(String path, Map<String, String> headers, byte[] body, long atNanos) {}

    /** How a path answers. */
    public record Behaviour(int status, long delayMillis, String location) {
        public static Behaviour ok() {
            return new Behaviour(200, 0, null);
        }

        public static Behaviour status(int status) {
            return new Behaviour(status, 0, null);
        }

        public static Behaviour slow(long millis) {
            return new Behaviour(200, millis, null);
        }

        public static Behaviour redirect(String to) {
            return new Behaviour(301, 0, to);
        }
    }

    private final HttpServer server;
    private final Map<String, Behaviour> behaviours = new ConcurrentHashMap<>();
    private final List<Received> received = new CopyOnWriteArrayList<>();

    public StubMerchant() {
        try {
            server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext(
                "/",
                exchange -> {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    Map<String, String> headers = new ConcurrentHashMap<>();
                    exchange.getRequestHeaders()
                            .forEach((k, v) -> headers.put(k.toLowerCase(), String.join(",", v)));
                    String path = exchange.getRequestURI().getPath();
                    received.add(new Received(path, headers, body, System.nanoTime()));
                    Behaviour b = behaviours.getOrDefault(path, Behaviour.ok());
                    if (b.delayMillis() > 0) {
                        try {
                            Thread.sleep(b.delayMillis());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    if (b.location() != null) {
                        exchange.getResponseHeaders().add("Location", b.location());
                    }
                    byte[] reply = "{\"received\":true}".getBytes();
                    try {
                        exchange.sendResponseHeaders(b.status(), reply.length);
                        exchange.getResponseBody().write(reply);
                    } catch (IOException ignored) {
                        // the client gave up (timeout test)
                    }
                    exchange.close();
                });
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String url(String host, String path) {
        return "http://" + host + ":" + port() + path;
    }

    public void on(String path, Behaviour behaviour) {
        behaviours.put(path, behaviour);
    }

    public List<Received> received(String path) {
        return received.stream().filter(r -> r.path().equals(path)).toList();
    }

    public void reset() {
        behaviours.clear();
        received.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
