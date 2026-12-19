package com.paystream.security;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.security.app.ChoresEndpoint;
import com.paystream.security.app.SecuredTestApplication;
import com.paystream.security.ops.OperatorTokens;
import com.paystream.test.passport.TestPassports;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * F13-a..d (phase-13 §8): the management port of a service with the starter. Health and info are
 * open; every other endpoint needs an operator token; a passport (any role) is not one; every call
 * that isn't public is audited, refused ones included, and the token never reaches a log.
 */
@SpringBootTest(
        classes = SecuredTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "management.server.port=0",
            "management.endpoints.web.exposure.include=health,info,chores"
        })
@ExtendWith(OutputCaptureExtension.class)
class OperatorSecurityIT {

    // TEST-ONLY tokens: format-valid, used nowhere else.
    static final String ALICE = "pso_alice_" + "A".repeat(43);
    static final String BOB = "pso_bob_" + "b-_9".repeat(10) + "xyz";
    static final String CAROL = "pso_carol_" + "C".repeat(43); // well formed, not configured

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    final AuditEvents audit = new AuditEvents();

    @LocalManagementPort int managementPort;
    @LocalServerPort int port;
    @Autowired MeterRegistry meters;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
        registry.add(
                "paystream.ops.operators",
                () ->
                        "alice:"
                                + OperatorTokens.hashHex(ALICE)
                                + ", bob:"
                                + OperatorTokens.hashHex(BOB));
    }

    @BeforeEach
    void listen() {
        audit.start();
    }

    @AfterEach
    void stop() {
        audit.stop();
    }

    @Test
    void healthAndInfoAreOpen() throws Exception {
        assertThat(send("GET", "/actuator/health", null, null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/info", null, null).statusCode()).isEqualTo(200);
        // Open means GET only: any other method on them is an operator call like the rest.
        for (String method : new String[] {"POST", "DELETE"}) {
            assertThat(send(method, "/actuator/health", null, "{}").statusCode()).isEqualTo(401);
            assertThat(send(method, "/actuator/info", null, "{}").statusCode()).isEqualTo(401);
        }
    }

    @Test
    void operatorEndpointsRefuseEverythingButAnOperatorToken(CapturedOutput output)
            throws Exception {
        int before = ChoresEndpoint.WRITES.get();
        String owner =
                TestPassports.user(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.MERCHANT_USER),
                        "OWNER");
        String wrongSecret = "pso_alice_" + "B".repeat(43);
        for (String auth :
                new String[] {
                    null,
                    "Bearer",
                    "Bearer " + owner, // a passport is not an operator credential
                    "Bearer " + wrongSecret,
                    "Bearer " + CAROL,
                    "Bearer " + ALICE + "x", // malformed
                    "Basic " + ALICE,
                    ALICE // no scheme
                }) {
            HttpResponse<String> post =
                    send("POST", "/actuator/chores", auth, "{\"action\":\"x\"}");
            assertThat(post.statusCode()).as(String.valueOf(auth)).isEqualTo(401);
            assertThat(post.headers().firstValue("Content-Type"))
                    .hasValue("application/problem+json");
            assertThat(post.body()).contains("\"code\":\"AUTHENTICATION_FAILED\"");
            assertThat(send("GET", "/actuator/chores", auth, null).statusCode()).isEqualTo(401);
        }
        assertThat(ChoresEndpoint.WRITES.get()).as("never ran").isEqualTo(before);
        assertThat(audit.events())
                .hasSize(16)
                .allSatisfy(e -> {
                    assertThat(e.getFormattedMessage()).startsWith("operator call refused: ");
                    assertThat(e.getLevel()).isEqualTo(Level.WARN);
                    assertThat(fields(e))
                            .containsEntry("audit.operator", "-")
                            .containsEntry("audit.action", "none")
                            .containsEntry("audit.outcome", "refused")
                            .containsEntry("audit.status", 401)
                            .containsEntry(
                                    "audit.request",
                                    e.getFormattedMessage().contains("GET")
                                            ? "GET /chores"
                                            : "POST /chores");
                });
        assertThat(output.getOut()).doesNotContain(ALICE).doesNotContain(wrongSecret);
        assertThat(
                        meters.counter(
                                        "paystream.ops.actions",
                                        "action",
                                        "none",
                                        "outcome",
                                        "refused")
                                .count())
                .isGreaterThanOrEqualTo(16);
    }

    @Test
    void anOperatorRunsTheEndpointAndIsAudited(CapturedOutput output) throws Exception {
        HttpResponse<String> r =
                send("POST", "/actuator/chores", "Bearer " + ALICE, "{\"action\":\"rebuild\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"action\":\"rebuild\"");
        assertThat(send("GET", "/actuator/chores", "bearer " + BOB, null).statusCode())
                .isEqualTo(200);

        assertThat(audit.events())
                .extracting(e ->
                        fields(e).get("audit.operator")
                                + " "
                                + fields(e).get("audit.action")
                                + " "
                                + fields(e).get("audit.outcome"))
                .containsExactly("alice chores.rebuild ok", "bob chores.get ok");
        assertThat(audit.events()).allSatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.INFO));
        assertThat(audit.events().getFirst().getFormattedMessage())
                .isEqualTo("operator action: alice chores.rebuild ok (200)");
        assertThat(output.getOut())
                .contains("operator action: alice chores.rebuild ok (200)")
                .doesNotContain(ALICE)
                .doesNotContain(BOB);
        assertThat(
                        meters.counter(
                                        "paystream.ops.actions",
                                        "action",
                                        "chores.rebuild",
                                        "outcome",
                                        "ok")
                                .count())
                .isEqualTo(1);
        // A bad argument is the operator's mistake, not a refusal.
        assertThat(send("POST", "/actuator/chores", "Bearer " + ALICE, "{}").statusCode())
                .isEqualTo(400);
        assertThat(fields(audit.events().getLast())).containsEntry("audit.outcome", "rejected");
    }

    @Test
    void healthIsNotAudited() throws Exception {
        send("GET", "/actuator/health", null, null);
        send("GET", "/actuator/info", null, null);
        assertThat(audit.events()).isEmpty();
    }

    private static Map<String, Object> fields(ILoggingEvent e) {
        Map<String, Object> m = new LinkedHashMap<>();
        e.getKeyValuePairs().forEach(kv -> m.put(kv.key, kv.value));
        return m;
    }

    @Test
    void theApplicationPortStillTakesPassports() throws Exception {
        String key =
                TestPassports.apiKey(
                        PublicIds.newId(IdPrefix.MERCHANT),
                        PublicIds.newId(IdPrefix.API_KEY),
                        "test");
        HttpResponse<String> r =
                HTTP.send(
                        HttpRequest.newBuilder(
                                        URI.create("http://localhost:" + port + "/v1/whoami"))
                                .header("Authorization", "Bearer " + key)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        // ...and an operator token is not a passport.
        HttpResponse<String> op =
                HTTP.send(
                        HttpRequest.newBuilder(
                                        URI.create("http://localhost:" + port + "/v1/whoami"))
                                .header("Authorization", "Bearer " + ALICE)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(op.statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> send(String method, String path, String auth, String body)
            throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
