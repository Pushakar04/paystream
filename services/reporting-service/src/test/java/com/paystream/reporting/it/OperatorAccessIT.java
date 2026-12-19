package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.security.ops.OperatorTokens;
import com.paystream.test.passport.TestPassports;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * F13-a/b/d on reporting's real management port (phase-13 §8). Before 13a the projections endpoint
 * wanted a gateway passport, which no operator can get: it was unusable, not open (phase-13 §12).
 */
class OperatorAccessIT extends AbstractReportingIT {

    static final String TOKEN = "pso_ops-test_" + "T".repeat(43); // TEST-ONLY

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalManagementPort int managementPort;

    @DynamicPropertySource
    static void operators(DynamicPropertyRegistry registry) {
        registry.add("paystream.ops.operators", () -> "ops-test:" + OperatorTokens.hashHex(TOKEN));
    }

    @Test
    void projectionsNeedAnOperatorTokenAndMetricsDoNot() throws Exception {
        String owner =
                TestPassports.user(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.MERCHANT_USER),
                        "OWNER");
        assertThat(send("POST", "/actuator/projections", null).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/actuator/projections", owner).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/actuator/projections", null).statusCode()).isEqualTo(401);

        HttpResponse<String> verify = send("POST", "/actuator/projections", TOKEN);
        assertThat(verify.statusCode()).isEqualTo(200);
        assertThat(verify.body()).contains("\"status\":\"ok\"");
        assertThat(send("GET", "/actuator/projections", TOKEN).statusCode()).isEqualTo(200);

        HttpResponse<String> prometheus = send("GET", "/actuator/prometheus", null);
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.body())
                .contains("paystream_ops_actions_total{action=\"projections.verify\",")
                .contains("outcome=\"refused\"");
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> send(String method, String path, String bearer) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path))
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                method.equals("POST")
                                        ? HttpRequest.BodyPublishers.ofString(
                                                "{\"action\":\"verify\"}")
                                        : HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
