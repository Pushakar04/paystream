package com.paystream.test.faults;

import com.paystream.test.containers.ContainerImages;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.testcontainers.Testcontainers;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

/**
 * Fault injection for the Phase 11 fault suite (design §8, P11-12): a Toxiproxy TCP proxy between
 * the code under test and one of its dependencies. The test points the code at {@link
 * #host()}:{@link #port()} instead of at the dependency, then makes the connection slow ({@link
 * #latency}), drops it ({@link #down}) and heals it ({@link #heal}).
 *
 * <p>Why TCP and not a mock: a mock answers "error"; a slow or broken network makes the client
 * wait, time out, get half a response or a reset, which is exactly what the code must classify. One
 * Toxiproxy container per test JVM, started on first use.
 *
 * <p>Note on {@link #down}: the client connects to Docker's published port, which accepts the
 * connection and then closes it when the proxy is off. The client sees a reset after connecting,
 * not a refused connection: "maybe sent", as it would be for a real middlebox. A truly refused
 * connection (nothing listening) is covered by tests against a closed local port.
 */
public final class FaultProxy {

    /** Toxiproxy's control API, and the first of the ports it can listen on. */
    private static final int FIRST_PROXY_PORT = 8666;

    private static final int LAST_PROXY_PORT = 8697;

    private static ToxiproxyContainer container;
    private static ToxiproxyClient client;
    private static int nextPort = FIRST_PROXY_PORT;
    private static final Set<Integer> exposedHostPorts = new HashSet<>();

    private final Proxy proxy;
    private final int listenPort;

    private FaultProxy(Proxy proxy, int listenPort) {
        this.proxy = proxy;
        this.listenPort = listenPort;
    }

    /**
     * A proxy to {@code hostPort} on this machine: a process the test started, such as the acquirer
     * simulator.
     */
    public static synchronized FaultProxy toHostPort(String name, int hostPort) {
        if (exposedHostPorts.add(hostPort)) {
            Testcontainers.exposeHostPorts(hostPort); // before the container starts, if first
        }
        start();
        if (nextPort > LAST_PROXY_PORT) {
            throw new IllegalStateException("Toxiproxy has no free port left for " + name);
        }
        int port = nextPort++;
        try {
            Proxy proxy =
                    client.createProxy(
                            name, "0.0.0.0:" + port, "host.testcontainers.internal:" + hostPort);
            return new FaultProxy(proxy, port);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void start() {
        if (container == null) {
            container = new ToxiproxyContainer(ContainerImages.TOXIPROXY);
            container.start();
            client = new ToxiproxyClient(container.getHost(), container.getControlPort());
        }
    }

    /** Where the code under test connects instead of the dependency. */
    public String host() {
        return container.getHost();
    }

    public int port() {
        return container.getMappedPort(listenPort);
    }

    public String httpUrl() {
        return "http://" + host() + ":" + port();
    }

    /** Every answer arrives {@code latency} late. */
    public FaultProxy latency(Duration latency) {
        try {
            proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, latency.toMillis());
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Every connection, open or new, is reset (TCP RST, "connection reset by peer") as soon as data
     * flows: what a crashed database or a failover looks like to a connection in the middle of a
     * transaction.
     */
    public FaultProxy resetPeer() {
        try {
            proxy.toxics().resetPeer("reset-peer", ToxicDirection.UPSTREAM, 0);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The dependency is unreachable: new connections are dropped, open ones closed. */
    public FaultProxy down() {
        try {
            proxy.disable();
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** No faults: the proxy passes everything through again. */
    public FaultProxy heal() {
        try {
            for (var toxic : proxy.toxics().getAll()) {
                toxic.remove();
            }
            proxy.enable();
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
