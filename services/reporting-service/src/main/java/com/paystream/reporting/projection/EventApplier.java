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

    private final EventArchive archive;
    private final ProjectionStore live;

    public EventApplier(EventArchive archive, ProjectionStore live) {
        this.archive = archive;
        this.live = live;
    }

    /**
     * @return {@code false} for a duplicate, which changes nothing
     */
    @Transactional
    public boolean apply(ArchivedEvent archived, EventEnvelope envelope) {
        if (!archive.append(archived)) {
            return false;
        }
        live.project(envelope);
        return true;
    }
}
