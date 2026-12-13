package com.paystream.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.test.containers.MySqlContainerConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * Phase 1 exit-criterion test: the service boots against a real MySQL (Testcontainers), Flyway
 * migrates, and the operational endpoints behave as the platform expects.
 *
 * <p>Uses the JDK HttpClient on purpose: it exercises the real HTTP stack (Tomcat, filters, content
 * negotiation), unlike MockMvc.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(MySqlContainerConfig.class)
@ActiveProfiles("it")
class MerchantServiceSmokeIT {

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort int port;
    @Autowired Flyway flyway;

    @Test
    void readinessIsUpWhenDatabaseIsReachable() throws Exception {
        HttpResponse<String> response = get("/actuator/health/readiness");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void flywayAppliedBaseline() {
        assertThat(flyway.info().applied()).isNotEmpty();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1");
    }

    @Test
    void prometheusMetricsAreExposed() throws Exception {
        HttpResponse<String> response = get("/actuator/prometheus");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("jvm_memory_used_bytes")
                .contains("hikaricp_connections_active")
                .contains("application=\"merchant-service\"");
    }

    @Test
    void unknownRouteReturnsProblemJsonWithRequestId() throws Exception {
        HttpResponse<String> response = get("/v1/nope");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/problem+json"));
        assertThat(response.headers().firstValue("X-Request-Id"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("req_"));
        assertThat(response.body()).contains("\"code\":\"RESOURCE_NOT_FOUND\"");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
