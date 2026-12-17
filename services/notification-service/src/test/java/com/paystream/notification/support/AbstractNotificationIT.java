package com.paystream.notification.support;

import com.paystream.notification.endpoint.AddressResolver;
import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.passport.TestPassports;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole service against MySQL, HTTP on a random port, gateway passports from {@link
 * TestPassports}. DNS is a fixed table ({@link #DNS}) so no test depends on the network.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({MySqlContainerConfig.class, AbstractNotificationIT.FakeDns.class})
@ActiveProfiles("it")
public abstract class AbstractNotificationIT {

    public static final Map<String, String> DNS =
            Map.of(
                    "hooks.example.com", "93.184.216.34",
                    "other.example.com", "93.184.216.35",
                    "internal.example.com", "10.0.3.7",
                    "metadata.example.com", "169.254.169.254");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeDns {
        @Bean
        @Primary
        AddressResolver fakeDns() {
            return host -> {
                String ip = DNS.get(host);
                if (ip == null) {
                    if (host.matches("[0-9.]+") || host.contains(":")) {
                        return List.of(InetAddress.getByName(host)); // literal, no lookup
                    }
                    throw new UnknownHostException(host);
                }
                return List.of(InetAddress.getByName(ip));
            };
        }
    }

    public record Response(int status, JsonNode body, java.net.http.HttpHeaders headers) {
        public String text(String field) {
            JsonNode n = body.get(field);
            return n == null || n.isNull() ? null : n.asString();
        }
    }

    protected Response call(String method, String path, String passport, Object body) {
        try {
            HttpRequest.Builder b =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .header("Content-Type", "application/json")
                            .method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(
                                                    body instanceof String s
                                                            ? s
                                                            : JSON.writeValueAsString(body)));
            if (passport != null) {
                b.header("Authorization", "Bearer " + passport);
            }
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json = r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
            return new Response(r.statusCode(), json, r.headers());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
