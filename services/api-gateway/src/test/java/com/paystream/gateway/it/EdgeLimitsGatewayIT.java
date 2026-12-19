package com.paystream.gateway.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.gateway.edge.EdgeLimitsWebFilter;
import com.paystream.gateway.support.AbstractGatewayIT;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Security headers on every response; 413 and 431 at the edge (Phase 13 §2.10, F13-k). */
class EdgeLimitsGatewayIT extends AbstractGatewayIT {

    static final int MB = 1024 * 1024;

    static void assertSecurityHeaders(Response r) {
        assertThat(r.header("Cache-Control")).as("Cache-Control").isEqualTo("no-store");
        assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.header("Referrer-Policy")).isEqualTo("no-referrer");
    }

    Response post(String path, HttpRequest.BodyPublisher body, Map<String, String> headers) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .header("Content-Type", "application/json")
                            .POST(body);
            headers.forEach(b::header);
            HttpResponse<String> raw = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(
                    raw.statusCode(), raw.body().isBlank() ? null : JSON.readTree(raw.body()), raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] json(int size) {
        byte[] b = new byte[size];
        java.util.Arrays.fill(b, (byte) ' ');
        b[0] = '{';
        b[size - 1] = '}';
        return b;
    }

    /** Unknown length: the client sends it chunked, with no Content-Length. */
    static HttpRequest.BodyPublisher chunked(byte[] body) {
        return HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body));
    }

    @Test
    void successAndErrorResponsesCarryTheSecurityHeaders() {
        Response ok = send("POST", "/v1/auth/login", Map.of());
        assertThat(ok.status()).isEqualTo(200);
        assertSecurityHeaders(ok);

        Response unauthenticated = get("/v1/merchants/me", null);
        assertThat(unauthenticated.status()).isEqualTo(401);
        assertSecurityHeaders(unauthenticated);

        Response notFound = send("GET", "/v1/nope", Map.of());
        assertThat(notFound.status()).isEqualTo(404);
        assertSecurityHeaders(notFound);
    }

    @Test
    void aServiceCannotWeakenTheCachingPolicy() {
        Response r =
                send(
                        "POST",
                        "/v1/auth/login",
                        Map.of("X-Stub-Cache-Control", "public, max-age=3600"));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.raw().headers().allValues("Cache-Control")).containsExactly("no-store");
    }

    @Test
    void publicKeysMayBeCachedButKeepTheOtherHeaders() {
        Response r = get("/.well-known/passport-jwks.json", null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.header("Cache-Control")).isNotEqualTo("no-store");
        assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    @Test
    void aBodyOfExactlyTheLimitPassesAndOneByteMoreIs413() {
        Response atLimit =
                post("/v1/auth/login", HttpRequest.BodyPublishers.ofByteArray(json(MB)), Map.of());
        assertThat(atLimit.status()).isEqualTo(200);
        assertThat(atLimit.body().path("body_bytes").asInt()).isEqualTo(MB);

        Response over =
                post(
                        "/v1/auth/login",
                        HttpRequest.BodyPublishers.ofByteArray(json(MB + 1)),
                        Map.of());
        assertThat(over.status()).isEqualTo(413);
        assertThat(over.code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(over.header("Content-Type")).startsWith("application/problem+json");
        assertThat(over.body().path("request_id").asString()).startsWith("req_");
        assertSecurityHeaders(over);
    }

    @Test
    void aTwoMegabyteBodyIsRefusedBeforeAuthentication() {
        Response r =
                post(
                        "/v1/payments",
                        HttpRequest.BodyPublishers.ofByteArray(json(2 * MB)),
                        Map.of("Authorization", "Bearer ps_test_whatever"));
        assertThat(r.status()).isEqualTo(413);
        assertThat(STUB.verifyCalls.get()).as("no key verification was spent on it").isZero();
    }

    @Test
    void aChunkedBodyIsCountedWhileItStreams() {
        Response small = post("/v1/auth/login", chunked(json(10_000)), Map.of());
        assertThat(small.status()).isEqualTo(200);
        assertThat(small.body().path("body_bytes").asInt()).isEqualTo(10_000);

        Response big = post("/v1/auth/login", chunked(json(2 * MB)), Map.of());
        assertThat(big.status()).isEqualTo(413);
        assertThat(big.code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertSecurityHeaders(big);
    }

    @Test
    void headersOver16KbAre431WithProblemJson() {
        Response ok = send("POST", "/v1/auth/login", Map.of("X-Note", "a".repeat(8 * 1024)));
        assertThat(ok.status()).isEqualTo(200);

        Response r = send("POST", "/v1/auth/login", Map.of("X-Note", "a".repeat(32 * 1024)));
        assertThat(r.status()).isEqualTo(431);
        assertThat(r.code()).isEqualTo("REQUEST_HEADERS_TOO_LARGE");
        assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        assertSecurityHeaders(r);
    }

    @Test
    void manySmallHeadersCountTogether() {
        Map<String, String> many = new java.util.HashMap<>();
        for (int i = 0; i < 20; i++) {
            many.put("X-Part-" + i, "b".repeat(1024));
        }
        assertThat(send("POST", "/v1/auth/login", many).status()).isEqualTo(431);
    }

    @Test
    void pastNettysOwnLimitTheServerRefusesBeforeAnyCodeRuns() {
        Response r = send("POST", "/v1/auth/login", Map.of("X-Note", "a".repeat(80 * 1024)));
        assertThat(r.status()).isEqualTo(431);
        assertThat(EdgeLimitsWebFilter.MAX_HEADER_BYTES).isEqualTo(16 * 1024);
    }
}
