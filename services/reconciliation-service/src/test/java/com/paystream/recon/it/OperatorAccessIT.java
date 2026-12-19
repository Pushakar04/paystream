package com.paystream.recon.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.recon.support.AbstractReconIT;
import com.paystream.security.ops.OperatorTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * F13-a/b/d on reconciliation's real management port (phase-13 §8). Before 13a anyone who could
 * reach the port could run a rescan: the service had no security at all (phase-13 §12).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OperatorAccessIT extends AbstractReconIT {

    static final String TOKEN = "pso_ops-test_" + "R".repeat(43); // TEST-ONLY

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalManagementPort int managementPort;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void operators(DynamicPropertyRegistry registry) {
        registry.add("paystream.ops.operators", () -> "ops-test:" + OperatorTokens.hashHex(TOKEN));
    }

    @Test
    void aRescanNeedsAnOperatorToken() throws Exception {
        assertThat(send(managementPort, "POST", "/actuator/reconciliation", null).statusCode())
                .isEqualTo(401);
        assertThat(send(managementPort, "GET", "/actuator/reconciliation", null).statusCode())
                .isEqualTo(401);
        assertThat(send(managementPort, "POST", "/actuator/reconciliation", TOKEN).statusCode())
                .isEqualTo(200);
        assertThat(send(managementPort, "GET", "/actuator/reconciliation", TOKEN).statusCode())
                .isEqualTo(200);
        assertThat(send(managementPort, "GET", "/actuator/health", null).statusCode())
                .isEqualTo(200);
        assertThat(send(managementPort, "GET", "/actuator/prometheus", null).statusCode())
                .isEqualTo(200);
    }

    @Test
    void theApplicationPortServesNothing() throws Exception {
        // No API (passport disabled): every request refused, even with an operator token.
        for (HttpResponse<String> r :
                java.util.List.of(
                        send(port, "GET", "/v1/anything", null),
                        send(port, "POST", "/v1/anything", TOKEN),
                        send(port, "POST", "/actuator/reconciliation", TOKEN))) {
            assertThat(r.statusCode()).isEqualTo(403);
            assertThat(r.headers().firstValue("Content-Type"))
                    .hasValueSatisfying(
                            ct -> assertThat(ct).startsWith("application/problem+json"));
        }
    }

    private static HttpResponse<String> send(int port, String method, String path, String bearer)
            throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                method.equals("POST")
                                        ? HttpRequest.BodyPublishers.ofString("{}")
                                        : HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
