package com.paystream.gateway.auth;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.ReactiveRedisMessageListenerContainer;
import reactor.core.Disposable;
import reactor.util.retry.Retry;

/**
 * Listens on {@code apikey-revocations} (published by merchant-service on revoke/rotate) and evicts
 * the key from this instance's cache within about a second.
 *
 * <p>Redis pub/sub is fire-and-forget: while this instance is disconnected, messages are lost. The
 * subscription retries forever, and the 10 s L1 TTL bounds what a missed message can cost.
 */
public class RevocationListener {

    public static final String CHANNEL = "apikey-revocations"; // contract with merchant-service

    private static final Logger log = LoggerFactory.getLogger(RevocationListener.class);

    private final ReactiveRedisConnectionFactory connectionFactory;
    private final ApiKeyAuthenticator authenticator;
    private volatile Disposable subscription;

    public RevocationListener(
            ReactiveRedisConnectionFactory connectionFactory, ApiKeyAuthenticator authenticator) {
        this.connectionFactory = connectionFactory;
        this.authenticator = authenticator;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        ReactiveRedisMessageListenerContainer container =
                new ReactiveRedisMessageListenerContainer(connectionFactory);
        subscription =
                container
                        .receive(ChannelTopic.of(CHANNEL))
                        .flatMap(message -> {
                            log.info("API key revoked, evicting prefix {}", message.getMessage());
                            return authenticator.evict(message.getMessage());
                        })
                        .doOnError(e -> log.warn("Revocation subscription lost: {}", e.toString()))
                        .retryWhen(
                                Retry.backoff(Long.MAX_VALUE, Duration.ofMillis(500))
                                        .maxBackoff(Duration.ofSeconds(5)))
                        .subscribe();
    }

    public void stop() {
        if (subscription != null) {
            subscription.dispose();
        }
    }
}
