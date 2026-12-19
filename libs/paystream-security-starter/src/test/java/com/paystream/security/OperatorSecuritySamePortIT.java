package com.paystream.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.security.app.SecuredTestApplication;
import com.paystream.security.ops.OperatorTokens;
import com.paystream.test.passport.TestPassports;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * merchant- and payment-service serve actuator on their application port. The operator chain still
 * takes actuator requests there; the passport chain keeps everything else.
 */
@SpringBootTest(
        classes = SecuredTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.endpoints.web.exposure.include=health,chores")
class OperatorSecuritySamePortIT {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
        registry.add(
                "paystream.ops.operators",
                () -> "alice:" + OperatorTokens.hashHex(OperatorSecurityIT.ALICE));
    }

    @Test
    void actuatorOnTheApplicationPortIsForOperators() throws Exception {
        String owner =
                TestPassports.user(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.MERCHANT_USER),
                        "OWNER");
        assertThat(status("GET", "/actuator/health", null)).isEqualTo(200);
        assertThat(status("POST", "/actuator/chores", owner)).isEqualTo(401);
        assertThat(status("POST", "/actuator/chores", OperatorSecurityIT.ALICE)).isEqualTo(200);
        assertThat(status("GET", "/v1/whoami", owner)).isEqualTo(200);
        assertThat(status("GET", "/v1/whoami", OperatorSecurityIT.ALICE)).isEqualTo(401);
    }

    private int status(String method, String path, String bearer) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                method.equals("POST")
                                        ? HttpRequest.BodyPublishers.ofString("{\"action\":\"a\"}")
                                        : HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
