package com.paystream.reporting.projection;

import com.paystream.events.EventEnvelope;
import com.paystream.reporting.archive.ArchivedEvent;
import com.paystream.reporting.archive.EventArchive;
import org.springframework.transaction.annotation.Transactional;

/**
 * One event, one transaction (phase-12 §2): archive it, and if it is new, apply it to the live read
 * models. A crash between the two is impossible: both commit or neither does.
 */
public class EventApplier {

    private final ProjectionLock lock;
    private final EventArchive archive;
    private final ProjectionStore live;

    public EventApplier(ProjectionLock lock, EventArchive archive, ProjectionStore live) {
        this.lock = lock;
        this.archive = archive;
        this.live = live;
    }

    /**
     * @return {@code false} for a duplicate, which changes nothing
     */
    @Transactional
    public boolean apply(ArchivedEvent archived, EventEnvelope envelope) {
        lock.share(); // first: waits while a verify or a swap holds the lock (§14.1)
        if (!archive.append(archived)) {
            return false;
        }
        live.project(envelope);
        return true;
    }
}
