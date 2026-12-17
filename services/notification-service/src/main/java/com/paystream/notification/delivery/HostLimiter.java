package com.paystream.notification.delivery;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Bulkheads (design §2.8, P10-9): at most {@code perHost} requests in flight to one host and {@code
 * total} overall. Never waits: a worker that can't get a permit gives its claim back for the next
 * pass, so a slow host slows only itself.
 */
public final class HostLimiter {

    private final int perHost;
    private final Semaphore total;
    private final ConcurrentHashMap<String, Semaphore> hosts = new ConcurrentHashMap<>();

    public HostLimiter(int perHost, int total) {
        if (perHost < 1 || total < perHost) {
            throw new IllegalArgumentException("need 1 <= per-host <= total");
        }
        this.perHost = perHost;
        this.total = new Semaphore(total);
    }

    /**
     * @return a permit to release, or null when the host (or everyone) is at the limit
     */
    public Permit tryAcquire(String host) {
        String key = host.toLowerCase(Locale.ROOT);
        Semaphore forHost = hosts.computeIfAbsent(key, h -> new Semaphore(perHost));
        if (!forHost.tryAcquire()) {
            return null;
        }
        if (!total.tryAcquire()) {
            forHost.release();
            return null;
        }
        return new Permit(forHost);
    }

    /** Free slots overall: the scheduler claims no more than this. */
    public int available() {
        return total.availablePermits();
    }

    public final class Permit implements AutoCloseable {
        private final Semaphore forHost;
        private boolean released;

        private Permit(Semaphore forHost) {
            this.forHost = forHost;
        }

        @Override
        public synchronized void close() {
            if (!released) {
                released = true;
                total.release();
                forHost.release();
            }
        }
    }
}
