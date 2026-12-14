package com.paystream.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.security.app.SecuredTestApplication;
import com.paystream.test.passport.TestPassports;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The starter's defaults, as a service without any security code of its own sees them (Phase 3
 * design §2.8). merchant-service's ITs cover the PublicEndpoints path.
 */
@SpringBootTest(
        classes = SecuredTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PassportSecurityAutoConfigurationIT {

    private static final String MER = PublicIds.newId(IdPrefix.MERCHANT);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort int port;

    @DynamicPropertySource
    static void passportKey(DynamicPropertyRegistry registry) {
        registry.add("paystream.security.passport.public-jwk", TestPassports::publicJwkJson);
    }

    @Test
    void identifiedCallersReachProtectedEndpointsAsACaller() throws Exception {
        String key = TestPassports.apiKey(MER, PublicIds.newId(IdPrefix.API_KEY), "test");
        HttpResponse<String> r = send("GET", "/v1/whoami", key);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"type\":\"API_KEY\"");
        String user = TestPassports.user(MER, PublicIds.newId(IdPrefix.MERCHANT_USER), "VIEWER");
        assertThat(send("GET", "/v1/whoami", user).statusCode()).isEqualTo(200);
    }

    @Test
    void withoutPublicEndpointsEverythingNeedsAPassport() throws Exception {
        HttpResponse<String> r = send("GET", "/v1/whoami", null);
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(r.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(r.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(r.body()).contains("\"code\":\"AUTHENTICATION_FAILED\"");
    }

    @Test
    void anonymousPassportsAreForbiddenOutsidePublicEndpoints() throws Exception {
        HttpResponse<String> r = send("GET", "/v1/whoami", TestPassports.anonymous("203.0.113.7"));
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":\"FORBIDDEN\"");
    }

    @Test
    void internalEndpointsNeedAServicePassport() throws Exception {
        String user = TestPassports.user(MER, PublicIds.newId(IdPrefix.MERCHANT_USER), "OWNER");
        assertThat(send("POST", "/internal/v1/ping", user).statusCode()).isEqualTo(403);
        assertThat(send("POST", "/internal/v1/ping", TestPassports.service()).statusCode())
                .isEqualTo(200);
    }

    @Test
    void forgedExpiredOrMisaddressedPassportsAre401() throws Exception {
        String usr = PublicIds.newId(IdPrefix.MERCHANT_USER);
        String[] bad = {
            TestPassports.builder()
                    .sub(usr)
                    .typ("USER")
                    .mer(MER)
                    .roles("OWNER")
                    .signedWith(TestPassports.ROGUE_KEY)
                    .sign(),
            TestPassports.builder()
                    .sub(usr)
                    .typ("USER")
                    .mer(MER)
                    .roles("OWNER")
                    .issuedAt(Instant.now().minus(Duration.ofMinutes(5)))
                    .sign(),
            TestPassports.builder()
                    .sub(usr)
                    .typ("USER")
                    .mer(MER)
                    .roles("OWNER")
                    .audience("paystream-dashboard")
                    .sign(),
            TestPassports.builder()
                    .sub(usr)
                    .typ("USER")
                    .mer(MER)
                    .roles("OWNER")
                    .issuer("someone-else")
                    .sign()
        };
        for (String passport : bad) {
            assertThat(send("GET", "/v1/whoami", passport).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void healthIsOpen() throws Exception {
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
    }

    @Test
    void startupFailsUnlessExactlyOnePassportKeySourceIsSet() {
        for (String[] args :
                new String[][] {
                    {},
                    {
                        "--paystream.security.passport.public-jwk=" + TestPassports.publicJwkJson(),
                        "--paystream.security.passport.jwk-set-uri=http://localhost:1/jwks"
                    }
                }) {
            try (var ctx =
                    new SpringApplicationBuilder(SecuredTestApplication.class)
                            .properties("server.port=0")
                            .run(args)) {
                throw new AssertionError("context started with " + String.join(" ", args));
            } catch (AssertionError e) {
                throw e;
            } catch (RuntimeException expected) {
                assertThat(rootMessage(expected)).contains("Set exactly one of");
            }
        }
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage();
    }

    private HttpResponse<String> send(String method, String path, String passport)
            throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .method(method, HttpRequest.BodyPublishers.noBody());
        if (passport != null) {
            b.header("Authorization", "Bearer " + passport);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
