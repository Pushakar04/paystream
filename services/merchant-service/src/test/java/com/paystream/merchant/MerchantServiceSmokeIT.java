package com.paystream.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.merchant.support.TestPassports;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Phase 1 exit-criterion test: the service boots against a real MySQL (Testcontainers), Flyway
 * migrates, and the operational endpoints behave as the platform expects.
 *
 * <p>Uses the JDK HttpClient on purpose: it exercises the real HTTP stack (Tomcat, filters, content
 * negotiation), unlike MockMvc.
 */
class MerchantServiceSmokeIT extends AbstractIntegrationTest {

    @Autowired Flyway flyway;

    @Test
    void readinessIsUpWhenDatabaseIsReachable() throws Exception {
        HttpResponse<String> response = rawGet("/actuator/health/readiness");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void flywayAppliedAllMigrations() {
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
    }

    @Test
    void prometheusMetricsAreExposed() throws Exception {
        HttpResponse<String> response = rawGet("/actuator/prometheus");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("jvm_memory_used_bytes")
                .contains("hikaricp_connections_active")
                .contains("application=\"merchant-service\"");
    }

    @Test
    void unauthenticatedRequestGetsProblemJson401WithRequestId() throws Exception {
        // Since Phase 2, every non-public route needs a passport, so an anonymous caller gets 401
        // before routing: unknown and existing routes look the same (no route enumeration).
        HttpResponse<String> response = rawGet("/v1/nope");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/problem+json"));
        assertThat(response.headers().firstValue("X-Request-Id"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("req_"));
        assertThat(response.body()).contains("\"code\":\"AUTHENTICATION_FAILED\"");
    }

    @Test
    void unknownRouteWithPassportReturns404ProblemJson() throws Exception {
        Response response = send("GET", "/v1/nope", TestPassports.service(), null);
        assertThat(response.status()).isEqualTo(404);
        assertThat(response.code()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    private HttpResponse<String> rawGet(String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
