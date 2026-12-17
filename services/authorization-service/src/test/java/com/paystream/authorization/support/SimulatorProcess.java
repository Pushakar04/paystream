package com.paystream.authorization.support;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * The real acquirer-simulator jar, started once per test JVM as a <b>separate process</b>: a black
 * box over real sockets, like a real bank. (In-process it would share our classpath and config.)
 *
 * <p>The jar path comes from failsafe ({@code acquirer.simulator.jar}); the reactor builds the
 * simulator first because this module depends on it (test scope, nothing on the classpath).
 */
public final class SimulatorProcess {

    /** Longer than the ITs' read timeout (1 s): the slow tokens make our client time out. */
    public static final Duration SLOW_DELAY = Duration.ofMillis(2500);

    private static SimulatorProcess instance;

    private final Process process;
    private final int port;
    private final String apiKey = "it-" + UUID.randomUUID();
    private final HttpClient http = HttpClient.newHttpClient();

    private SimulatorProcess() throws IOException, InterruptedException {
        String jar = System.getProperty("acquirer.simulator.jar");
        if (jar == null || !Files.exists(Path.of(jar))) {
            throw new IllegalStateException(
                    "acquirer-simulator jar not found at "
                            + jar
                            + ": build it first (./mvnw -pl simulators/acquirer-simulator"
                            + " package)");
        }
        port = freePort();
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path log = Files.createTempFile("acquirer-simulator", ".log");
        process =
                new ProcessBuilder(
                                List.of(
                                        java,
                                        "-jar",
                                        jar,
                                        "--server.port=" + port,
                                        "--simulator.api-key=" + apiKey,
                                        "--simulator.latency-min=0ms",
                                        "--simulator.latency-max=0ms",
                                        "--simulator.slow-delay=" + SLOW_DELAY.toMillis() + "ms",
                                        "--simulator.files-dir="
                                                + Files.createTempDirectory("acquirer-files")))
                        .redirectErrorStream(true)
                        .redirectOutput(log.toFile())
                        .start();
        Runtime.getRuntime().addShutdownHook(new Thread(process::destroy));
        awaitHealthy(log.toFile());
    }

    public static synchronized SimulatorProcess get() {
        if (instance == null) {
            try {
                instance = new SimulatorProcess();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return instance;
    }

    public String baseUrl() {
        return "http://localhost:" + port;
    }

    public int port() {
        return port;
    }

    /** Phase 9c's switch: the inquiry endpoint answers 503 while on. */
    public void statusOutage(boolean enabled) {
        post("/_sim/status-outage?enabled=" + enabled, "");
    }

    public String apiKey() {
        return apiKey;
    }

    /** How many operation POSTs carried this request id (inquiries are not counted). */
    public int calls(String requestId) {
        String body = get("/_sim/calls/" + requestId).body();
        return Integer.parseInt(body.replaceAll(".*\"calls\":(\\d+).*", "$1"));
    }

    /** POSTs directly, as if authorization-service had sent it before crashing. */
    public HttpResponse<String> post(String path, String json) {
        return send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("X-Api-Key", apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build());
    }

    private HttpResponse<String> get(String path) {
        return send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                        .header("X-Api-Key", apiKey)
                        .GET()
                        .build());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void awaitHealthy(File log) throws InterruptedException, IOException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException(
                        "acquirer-simulator exited:\n" + Files.readString(log.toPath()));
            }
            try {
                var r =
                        http.send(
                                HttpRequest.newBuilder(URI.create(baseUrl() + "/actuator/health"))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) {
                    return;
                }
            } catch (IOException notYet) {
                // still starting
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException(
                "acquirer-simulator did not start:\n" + Files.readString(log.toPath()));
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
