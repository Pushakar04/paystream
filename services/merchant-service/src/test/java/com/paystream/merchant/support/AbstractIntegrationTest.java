package com.paystream.merchant.support;

import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.containers.RedisContainerConfig;
import com.paystream.test.passport.TestPassports;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base for merchant-service integration tests: real MySQL + Redis (Testcontainers), the full HTTP
 * stack on a random port, and passports minted by {@link TestPassports}.
 *
 * <p>All subclasses share one Spring context (identical configuration), so the containers start
 * once per test run. Tests therefore must not depend on a clean database: each registers its own
 * merchant with a unique email.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({MySqlContainerConfig.class, RedisContainerConfig.class})
@ActiveProfiles("it")
public abstract class AbstractIntegrationTest {

    protected static final String PASSWORD = "correct horse battery staple";
    protected static final ObjectMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    protected final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;

    /** A response with its body parsed (null for an empty body). */
    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        public String code() {
            return body == null ? null : body.path("code").asString(null);
        }
    }

    /** A freshly registered merchant with its OWNER and a passport for that owner. */
    public record Tenant(String merchantId, String ownerId, String ownerEmail) {
        public String ownerPassport() {
            return TestPassports.user(merchantId, ownerId, "OWNER");
        }

        public String passport(String role) {
            return TestPassports.user(merchantId, ownerId, role);
        }
    }

    protected static String uniqueEmail() {
        return "u-" + UUID.randomUUID() + "@example.com";
    }

    protected Tenant registerTenant() {
        String email = uniqueEmail();
        Response r = post("/v1/merchants", null, registerBody(email));
        if (r.status() != 201) {
            throw new IllegalStateException("Registration failed: " + r.raw().body());
        }
        return new Tenant(
                r.body().path("merchant").path("id").asString(),
                r.body().path("owner").path("id").asString(),
                email);
    }

    protected static Map<String, Object> registerBody(String email) {
        return Map.of(
                "display_name", "Acme Shoes",
                "legal_name", "Acme Shoes Private Limited",
                "country", "IN",
                "default_currency", "INR",
                "owner", Map.of("email", email, "password", PASSWORD));
    }

    protected Response get(String path, String passport) {
        return send("GET", path, passport, null);
    }

    protected Response post(String path, String passport, Object body) {
        return send("POST", path, passport, body);
    }

    protected Response patch(String path, String passport, Object body) {
        return send("PATCH", path, passport, body);
    }

    protected Response delete(String path, String passport) {
        return send("DELETE", path, passport, null);
    }

    protected Response send(String method, String path, String passport, Object body) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(
                                                    JSON.writeValueAsString(body)));
            if (body != null) {
                b.header("Content-Type", "application/json");
            }
            if (passport != null) {
                b.header("Authorization", "Bearer " + passport);
            }
            HttpResponse<String> raw = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = raw.body().isBlank() ? null : JSON.readTree(raw.body());
            return new Response(raw.statusCode(), parsed, raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
