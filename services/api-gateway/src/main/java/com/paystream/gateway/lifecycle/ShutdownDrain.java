package com.paystream.gateway.lifecycle;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * The first step of a graceful shutdown (Phase 11, P11-11): keep serving for {@code
 * paystream.shutdown.drain-delay} after readiness went DOWN, so the load balancer stops routing to
 * this instance before the web server stops accepting.
 *
 * <p>Why it is needed: on close, Spring Boot publishes {@code ReadinessState.REFUSING_TRAFFIC} and
 * then immediately stops the lifecycle beans, including the web server's graceful shutdown (phase
 * {@code Integer.MAX_VALUE - 1024}), which refuses new connections at once. A load balancer only
 * notices readiness at its next health check, so without a pause the requests it still sends in
 * between are refused.
 *
 * <p>The gateway is reactive and does not use {@code paystream-web-starter}, whose servlet services
 * get the same class from there; keep the two in step.
 *
 * <p>This bean has the highest phase, so it is stopped first; it waits on its own thread and
 * reports done afterwards, so the other beans of the same phase (the outbox relay, which hands its
 * lease over at once) stop in parallel. The next phase, the web server's, starts only after the
 * wait.
 */
public class ShutdownDrain implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ShutdownDrain.class);

    private final Duration delay;
    private volatile boolean running;

    public ShutdownDrain(Duration delay) {
        if (delay == null || delay.isNegative()) {
            throw new IllegalStateException("paystream.shutdown.drain-delay must be 0 or more");
        }
        this.delay = delay;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        pause();
    }

    @Override
    public void stop(Runnable callback) {
        running = false;
        if (delay.isZero()) {
            callback.run();
            return;
        }
        Thread.ofPlatform()
                .name("shutdown-drain")
                .start(() -> {
                    try {
                        pause();
                    } finally {
                        callback.run();
                    }
                });
    }

    private void pause() {
        if (delay.isZero()) {
            return;
        }
        log.info("Readiness is DOWN; still serving for {} before stopping", delay);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE; // stopped first
    }

    public Duration delay() {
        return delay;
    }
}
