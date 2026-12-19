package com.paystream.gateway.support;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stands in for merchant-service in gateway tests (decision P2b-5: JDK HttpServer, no WireMock).
 *
 * <ul>
 *   <li>{@code POST /internal/v1/api-keys/verify}: valid if the key was registered with {@link
 *       #registerKey}; counts calls; answers 500 while {@link #down} is set.
 *   <li>{@code GET /.well-known/jwks.json}: public key of {@link #USER_TOKEN_KEY}.
 *   <li>Anything else: echoes the request (method, path, headers) as JSON, playing the role of the
 *       downstream service so tests can see exactly what the gateway forwarded.
 * </ul>
 */
public final class StubMerchantService {

    public static final ECKey USER_TOKEN_KEY = generate("merchant-test");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record KeyInfo(String keyId, String merchantId, String mode, Instant expiresAt) {}

    public final Map<String, KeyInfo> validKeys = new ConcurrentHashMap<>();
    public final AtomicInteger verifyCalls = new AtomicInteger();
    public volatile String lastVerifyAuthorization;
    public volatile boolean down;

    private final HttpServer server;

    public StubMerchantService() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void registerKey(String key, KeyInfo info) {
        validKeys.put(key, info);
    }

    public void reset() {
        validKeys.clear();
        verifyCalls.set(0);
        lastVerifyAuthorization = null;
        down = false;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/internal/v1/api-keys/verify")) {
                verify(ex);
            } else if (path.equals("/.well-known/jwks.json")) {
                respond(ex, 200, new JWKSet(USER_TOKEN_KEY.toPublicJWK()).toString());
            } else {
                echo(ex);
            }
        }
    }

    private void verify(HttpExchange ex) throws IOException {
        verifyCalls.incrementAndGet();
        lastVerifyAuthorization = ex.getRequestHeaders().getFirst("Authorization");
        if (down) {
            respond(ex, 500, "{}");
            return;
        }
        JsonNode body = JSON.readTree(ex.getRequestBody().readAllBytes());
        KeyInfo info = validKeys.get(body.path("api_key").asString(""));
        if (info == null
                || (info.expiresAt() != null && info.expiresAt().isBefore(Instant.now()))) {
            respond(ex, 401, "{\"code\":\"AUTHENTICATION_FAILED\"}");
            return;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("key_id", info.keyId());
        response.put("merchant_id", info.merchantId());
        response.put("mode", info.mode());
        response.put("expires_at", info.expiresAt() == null ? null : info.expiresAt().toString());
        respond(ex, 200, JSON.writeValueAsString(response));
    }

    private void echo(HttpExchange ex) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        ex.getRequestHeaders()
                .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("method", ex.getRequestMethod());
        response.put("path", ex.getRequestURI().getPath());
        response.put("headers", headers);
        response.put("body_bytes", ex.getRequestBody().readAllBytes().length);
        if (headers.containsKey("x-stub-cache-control")) {
            // a service answering with a weaker caching policy than the edge allows
            ex.getResponseHeaders().set("Cache-Control", headers.get("x-stub-cache-control"));
        }
        respond(ex, 200, JSON.writeValueAsString(response));
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static ECKey generate(String kid) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(kid).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
