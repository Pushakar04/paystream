/*
 * A merchant's webhook receiver: how to verify Paystream webhooks (README "Receiving webhooks").
 *
 * One file, JDK 21 only, no build:
 *
 *   WEBHOOK_SECRETS=whsec_... java samples/webhook-receiver/WebhookReceiver.java
 *
 * Listens on http://127.0.0.1:4242/webhooks (PORT to change it). WEBHOOK_SECRETS is a comma-separated
 * list: during a secret rotation, deploy the new secret next to the old one, then drop the old.
 *
 * What it does for every POST, in this order:
 *   1. verifies Paystream-Signature over the RAW body bytes (never re-serialized JSON), with a
 *      constant-time comparison, and rejects a timestamp more than 5 minutes away (replays) -> 400;
 *   2. drops an event it has already processed (Paystream-Event-Id): delivery is at-least-once;
 *   3. answers 2xx fast. Real work belongs in a queue after the answer: Paystream waits at most 10 s.
 *
 * The /_control endpoints exist only for scripts/e2e/phase-10.sh (fail the next N deliveries, list
 * what was received). A real receiver has no such thing.
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class WebhookReceiver {

    // README:begin
    /** A signature older or newer than this is refused: a captured request can't be replayed. */
    static final long TOLERANCE_SECONDS = 300;

    /**
     * True if {@code Paystream-Signature} ({@code t=<unix seconds>,v1=<hex>[,v1=<hex>]}) carries a
     * valid HMAC-SHA256 of {@code t + "." + rawBody} under one of {@code secrets}, and {@code t} is
     * within 5 minutes of now. During a rotation Paystream sends two v1 values (new and old secret):
     * any match is enough.
     */
    public static boolean verify(
            String signatureHeader, byte[] rawBody, List<String> secrets, long nowSeconds) {
        if (signatureHeader == null) {
            return false;
        }
        long t = -1;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                return false;
            }
            if (kv[0].equals("t")) {
                try {
                    t = Long.parseLong(kv[1]);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (kv[0].equals("v1")) {
                signatures.add(kv[1]);
            } // other schemes (v2, ...) are ignored: they may be added later
        }
        if (t < 0 || Math.abs(nowSeconds - t) > TOLERANCE_SECONDS) {
            return false;
        }
        for (String secret : secrets) {
            byte[] expected = hmacHex(secret, t, rawBody).getBytes(StandardCharsets.US_ASCII);
            for (String candidate : signatures) {
                // constant time: an attacker can't learn the signature byte by byte from timings
                if (MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** hex(HMAC-SHA256(key = secret as UTF-8, message = t + "." + rawBody)). */
    static String hmacHex(String secret, long t, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
    // README:end

    private static final Set<String> processed = ConcurrentHashMap.newKeySet();
    private static final List<String> received = new CopyOnWriteArrayList<>();
    private static final AtomicInteger failNext = new AtomicInteger();

    public static void main(String[] args) throws IOException {
        String configured = System.getenv("WEBHOOK_SECRETS");
        if (configured == null || configured.isBlank()) {
            System.err.println("Set WEBHOOK_SECRETS (the endpoint's whsec_..., comma-separated).");
            System.exit(2);
        }
        List<String> secrets = Arrays.stream(configured.split(",")).map(String::trim).toList();
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "4242"));
        HttpServer server =
                HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/webhooks", exchange -> webhook(exchange, secrets));
        server.createContext("/_control", WebhookReceiver::control);
        server.start();
        System.out.println(
                "Listening on http://127.0.0.1:" + port + "/webhooks with " + secrets.size()
                        + " secret(s)");
    }

    private static void webhook(HttpExchange exchange, List<String> secrets) throws IOException {
        if (!exchange.getRequestMethod().equals("POST")) {
            answer(exchange, 405, "");
            return;
        }
        byte[] raw = exchange.getRequestBody().readAllBytes(); // the raw bytes, before any parsing
        String eventId = exchange.getRequestHeaders().getFirst("Paystream-Event-Id");
        String type = exchange.getRequestHeaders().getFirst("Paystream-Event-Type");
        long now = System.currentTimeMillis() / 1000;
        if (!verify(exchange.getRequestHeaders().getFirst("Paystream-Signature"), raw, secrets, now)) {
            System.out.println("REJECTED " + eventId + ": bad or old signature");
            received.add(eventId + " " + type + " rejected");
            answer(exchange, 400, "{\"error\":\"invalid signature\"}");
            return;
        }
        if (failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            System.out.println("FAILING " + eventId + " on purpose (/_control/fail)");
            received.add(eventId + " " + type + " failed");
            answer(exchange, 503, "");
            return;
        }
        if (!processed.add(eventId)) {
            System.out.println("DUPLICATE " + eventId + ": already processed, acknowledged");
            received.add(eventId + " " + type + " duplicate");
            answer(exchange, 200, "{\"duplicate\":true}");
            return;
        }
        System.out.println("VERIFIED " + eventId + " " + type + " " + new String(raw, StandardCharsets.UTF_8));
        received.add(eventId + " " + type + " verified");
        answer(exchange, 200, "{\"received\":true}"); // then process it asynchronously
    }

    /** E2E only: POST /_control/fail?count=N, GET /_control/received (one line per request). */
    private static void control(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/_control/fail") && exchange.getRequestMethod().equals("POST")) {
            String query = String.valueOf(exchange.getRequestURI().getQuery());
            failNext.set(Integer.parseInt(query.replaceFirst(".*count=(\\d+).*", "$1")));
            answer(exchange, 200, "");
        } else if (path.equals("/_control/received")) {
            answer(exchange, 200, String.join("\n", received));
        } else {
            answer(exchange, 404, "");
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }
}
