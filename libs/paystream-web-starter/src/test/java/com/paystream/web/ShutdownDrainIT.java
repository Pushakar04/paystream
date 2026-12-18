package com.paystream.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.paystream.web.testapp.TestApplication;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * F11-l: SIGTERM with slow requests in flight. Readiness goes DOWN at once; new requests are still
 * served during the drain delay; after it the server refuses new connections; every in-flight
 * request still completes.
 *
 * <p>Deviation from the plan (payment-service): the order lives in this starter, which every
 * servlet service uses, so it is tested here on a minimal app, without MySQL or Kafka.
 */
@Tag("fault")
class ShutdownDrainIT {

    private static final Duration DRAIN = Duration.ofMillis(1500);
    private static final long SLOW_MS = 3500;

    @Test
    void inFlightRequestsFinishAndNewOnesAreServedUntilTheDrainEnds() throws Exception {
        ConfigurableApplicationContext app =
                new SpringApplicationBuilder(TestApplication.class)
                        .properties(
                                "server.port=0",
                                "server.shutdown=graceful",
                                "spring.lifecycle.timeout-per-shutdown-phase=20s",
                                "paystream.shutdown.drain-delay=" + DRAIN.toMillis() + "ms")
                        .run();
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        ApplicationAvailability availability = app.getBean(ApplicationAvailability.class);
        assertThat(availability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);

        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        List<CompletableFuture<HttpResponse<String>>> inFlight = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            inFlight.add(
                    client.sendAsync(get(port, SLOW_MS), HttpResponse.BodyHandlers.ofString()));
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> TestApplication.IN_FLIGHT.get() == 20);

        // t0: SIGTERM (what the JVM shutdown hook does)
        Thread closer = Thread.ofPlatform().name("sigterm").start(app::close);

        // readiness is DOWN from the first moment
        await().atMost(Duration.ofMillis(300))
                .until(() -> availability.getReadinessState() == ReadinessState.REFUSING_TRAFFIC);
        // during the drain a new request (new connection) is still served
        assertThat(freshGet(port).statusCode()).isEqualTo(200);

        // after the drain the server refuses new connections, while the slow ones still run
        Thread.sleep(DRAIN.toMillis() + 500);
        assertThat(TestApplication.IN_FLIGHT.get()).isEqualTo(20);
        assertThatThrownBy(() -> freshGet(port)).isInstanceOf(IOException.class);

        // and every in-flight request completes normally
        for (CompletableFuture<HttpResponse<String>> f : inFlight) {
            HttpResponse<String> r = f.get();
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("done");
        }
        closer.join(Duration.ofSeconds(20));
        assertThat(closer.isAlive()).isFalse();
    }

    private static HttpRequest get(int port, long ms) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/slow?ms=" + ms))
                .timeout(Duration.ofSeconds(15))
                .build();
    }

    /** A new client, so a new TCP connection, as a load balancer's next request would be. */
    private static HttpResponse<String> freshGet(int port) throws Exception {
        try (HttpClient fresh =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(1))
                        .build()) {
            return fresh.send(get(port, 0), HttpResponse.BodyHandlers.ofString());
        }
    }
}
