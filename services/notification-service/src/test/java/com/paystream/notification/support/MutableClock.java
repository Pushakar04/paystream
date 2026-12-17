package com.paystream.notification.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** A clock the test moves by hand: the retry schedule's 70 hours pass in milliseconds. */
public final class MutableClock extends Clock {

    private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    public Instant set(Instant instant) {
        now = instant.truncatedTo(ChronoUnit.MICROS); // DATETIME(6)
        return now;
    }

    public Instant advance(Duration d) {
        return set(now.plus(d));
    }

    /** Back to wall time, so tests don't see each other's moves. */
    public Instant reset() {
        return set(Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
