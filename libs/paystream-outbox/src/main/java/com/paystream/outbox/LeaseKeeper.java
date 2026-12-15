package com.paystream.outbox;

import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps this instance's view of the lease. {@link #tick()} runs on its own thread every {@code
 * lease-attempt-interval}, so a slow Kafka send never delays a renewal.
 *
 * <p>Local validity is measured from <b>before</b> the acquire statement was sent, with the
 * monotonic clock. The database computed its expiry later than that, so our estimate always ends
 * first: we stop acting as leader before the database would let anyone else start. The fencing
 * token (§2.5) covers what this can't: a process frozen between the check and the write.
 */
public class LeaseKeeper {

    private static final Logger log = LoggerFactory.getLogger(LeaseKeeper.class);

    private record Leadership(long token, long validUntilNanos) {}

    private final RelayLease lease;
    private final String owner;
    private final Duration ttl;
    private final LongSupplier nanoTime;
    private volatile Leadership current;

    public LeaseKeeper(RelayLease lease, String owner, Duration ttl) {
        this(lease, owner, ttl, System::nanoTime);
    }

    LeaseKeeper(RelayLease lease, String owner, Duration ttl, LongSupplier nanoTime) {
        this.lease = lease;
        this.owner = owner;
        this.ttl = ttl;
        this.nanoTime = nanoTime;
    }

    public void tick() {
        long start = nanoTime.getAsLong();
        OptionalLong token;
        try {
            token = lease.tryAcquire(owner, ttl);
        } catch (RuntimeException e) {
            // Database unreachable: keep what we have until it expires locally.
            log.warn("Outbox lease attempt failed: {}", e.toString());
            return;
        }
        Leadership before = current;
        if (token.isPresent()) {
            current = new Leadership(token.getAsLong(), start + ttl.toNanos());
            if (before == null || before.token() != token.getAsLong()) {
                log.info("Outbox relay leader: {} (token {})", owner, token.getAsLong());
            }
        } else {
            current = null;
            if (before != null) {
                log.info("Outbox relay lease lost by {}", owner);
            }
        }
    }

    /** The fence to write with, if this instance is leader right now. */
    public Optional<Fence> fence() {
        Leadership l = current;
        if (l == null || nanoTime.getAsLong() - l.validUntilNanos() >= 0) {
            return Optional.empty();
        }
        return Optional.of(new Fence(owner, l.token()));
    }

    public boolean isLeader() {
        return fence().isPresent();
    }

    /** A fenced write was refused: someone else holds the lease. */
    void lost() {
        if (current != null) {
            log.warn("Outbox relay {} was fenced out: another instance took the lease", owner);
        }
        current = null;
    }

    public void release() {
        boolean wasLeader = isLeader();
        current = null;
        if (wasLeader) {
            try {
                lease.release(owner);
            } catch (RuntimeException e) {
                log.warn("Outbox lease release failed (it will expire): {}", e.toString());
            }
        }
    }

    public String owner() {
        return owner;
    }
}
