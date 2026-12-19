package com.paystream.gateway.support;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.paystream.gateway.resilience.BackendBreakerFilter;
import com.paystream.test.containers.RedisContainerConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Gateway on a random port + Redis (Testcontainers) + {@link StubMerchantService}. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RedisContainerConfig.class)
@ActiveProfiles("it")
public abstract class AbstractGatewayIT {

    protected static final JsonMapper JSON = JsonMapper.builder().build();
    protected static final StubMerchantService STUB = new StubMerchantService();

    @DynamicPropertySource
    static void stubUrl(DynamicPropertyRegistry registry) {
        registry.add("paystream.gateway.merchant-service-url", STUB::url);
        registry.add("paystream.gateway.payment-service-url", STUB::url);
        registry.add("paystream.gateway.ledger-service-url", STUB::url);
        registry.add("paystream.gateway.notification-service-url", STUB::url);
        // Same stub under another host name, so a test can tell which backend a route reached.
        registry.add("paystream.gateway.reporting-service-url", AbstractGatewayIT::reportingUrl);
    }

    /** The stub as "reporting-service": requests reaching it carry {@code Host: localhost:…}. */
    protected static String reportingUrl() {
        return STUB.url().replace("127.0.0.1", "localhost");
    }

    protected final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort protected int port;
    @Autowired protected StringRedisTemplate redis;
    @Autowired protected BackendBreakerFilter breakers;

    @BeforeEach
    void resetState() {
        STUB.reset();
        breakers.reset(); // a test's 5xx must not leave a breaker open for the next one
        var keys = redis.keys("rl:*"); // rate-limit buckets: every test starts with full buckets
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        public String code() {
            return body == null ? null : body.path("code").asString(null);
        }

        /** For echoed requests: a header as the downstream service received it. */
        public String forwarded(String header) {
            JsonNode v = body.path("headers").path(header.toLowerCase());
            return v.isMissingNode() ? null : v.asString();
        }
    }

    protected Response send(String method, String path, Map<String, String> headers) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .method(
                                    method,
                                    method.equals("GET") || method.equals("DELETE")
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString("{}"));
            if (!method.equals("GET") && !method.equals("DELETE")) {
                b.header("Content-Type", "application/json");
            }
            headers.forEach(b::header);
            HttpResponse<String> raw = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = raw.body().isBlank() ? null : JSON.readTree(raw.body());
            return new Response(raw.statusCode(), parsed, raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected Response get(String path, String bearer) {
        return send(
                "GET",
                path,
                bearer == null ? Map.of() : Map.of("Authorization", "Bearer " + bearer));
    }

    /** A dashboard access token as merchant-service would issue it. */
    protected static String userToken(String userId, String merchantId, String role, Duration ttl) {
        return userToken(
                new JWTClaimsSet.Builder()
                        .issuer("paystream-merchant-service")
                        .audience("paystream-dashboard")
                        .subject(userId)
                        .claim("typ", "USER")
                        .claim("mer", merchantId)
                        .claim("roles", List.of(role))
                        .issueTime(new Date())
                        .expirationTime(Date.from(Instant.now().plus(ttl)))
                        .build());
    }

    protected static String userToken(JWTClaimsSet claims) {
        try {
            SignedJWT jwt =
                    new SignedJWT(
                            new JWSHeader.Builder(JWSAlgorithm.ES256)
                                    .keyID(StubMerchantService.USER_TOKEN_KEY.getKeyID())
                                    .build(),
                            claims);
            jwt.sign(new ECDSASigner(StubMerchantService.USER_TOKEN_KEY));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
