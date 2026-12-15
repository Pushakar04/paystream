package com.paystream.gateway.auth.revocation;

import com.paystream.gateway.auth.ApiKeyAuthenticator;
import java.time.Duration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.listener.MessageListener;

/**
 * No consumer group (a broadcast): <b>every</b> gateway instance reads every revocation and evicts
 * the key from its own in-process cache (L1), after deleting L2 (Phase 6, §2.7).
 *
 * <p>It starts at the end of the log and never commits: an instance that starts later has an empty
 * L1, so there is nothing old to evict. It never fails a record either: L1 eviction can't fail, the
 * L2 delete is best effort, and poison goes to the DLT through the L2 cleaner, not from here (one
 * dead letter per message, not one per instance).
 */
public class RevocationBroadcastListener implements MessageListener<String, byte[]> {

    public static final String GROUP_TAG = "broadcast";

    private static final Logger log = LoggerFactory.getLogger(RevocationBroadcastListener.class);

    private final RevocationEvents events;
    private final ApiKeyAuthenticator authenticator;
    private final Duration timeout;

    public RevocationBroadcastListener(
            RevocationEvents events, ApiKeyAuthenticator authenticator, Duration timeout) {
        this.events = events;
        this.authenticator = authenticator;
        this.timeout = timeout;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        String prefix;
        try {
            prefix = events.revokedPrefix(record, GROUP_TAG).orElse(null);
        } catch (PoisonEventException e) {
            log.warn(
                    "Undecodable message at {}-{}@{} ignored here (the L2 cleaner dead-letters it)",
                    record.topic(),
                    record.partition(),
                    record.offset());
            return;
        }
        if (prefix != null) {
            log.info("API key revoked, evicting prefix {}", prefix);
            authenticator.evict(prefix).block(timeout);
        }
    }
}
