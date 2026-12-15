package com.paystream.gateway.auth.revocation;

import com.paystream.gateway.auth.ApiKeyAuthenticator;
import java.time.Duration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.MessageListener;

/**
 * Consumer group {@code api-gateway} (a work queue): exactly one gateway instance handles each
 * revocation and deletes the key's shared Redis entry (L2). The offset is committed only after the
 * delete succeeds, so a revocation is never lost: if every gateway is down, the group resumes from
 * its last commit when one comes back (Phase 6, §2.7, F6-e).
 */
public class RevocationL2Cleaner implements MessageListener<String, byte[]> {

    private final RevocationEvents events;
    private final ApiKeyAuthenticator authenticator;
    private final Duration timeout;

    public RevocationL2Cleaner(
            RevocationEvents events, ApiKeyAuthenticator authenticator, Duration timeout) {
        this.events = events;
        this.authenticator = authenticator;
        this.timeout = timeout;
    }

    @Override
    public void onMessage(ConsumerRecord<String, byte[]> record) {
        String prefix = events.revokedPrefix(record, RevocationTopics.GROUP).orElse(null);
        if (prefix == null) {
            return;
        }
        try {
            authenticator.deleteShared(prefix).block(timeout);
        } catch (RuntimeException e) {
            throw new CacheUnavailableException("could not delete L2 entry of " + prefix, e);
        }
    }
}
