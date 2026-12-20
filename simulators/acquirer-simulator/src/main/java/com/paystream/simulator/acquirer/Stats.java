package com.paystream.simulator.acquirer;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Call counters for {@code /_sim/stats} (Phase 14 F12): how many requests of each operation reached
 * the bank, and how many of them the outage switch refused. They let a test measure that a circuit
 * breaker really cut the traffic, instead of trusting the breaker's own metrics.
 */
final class Stats {

    enum Op {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND,
        STATUS
    }

    private final Map<Op, LongAdder> received = new EnumMap<>(Op.class);
    private final LongAdder rejected = new LongAdder();

    Stats() {
        for (Op op : Op.values()) {
            received.put(op, new LongAdder());
        }
    }

    void received(Op op) {
        received.get(op).increment();
    }

    void rejected() {
        rejected.increment();
    }

    void reset() {
        received.values().forEach(LongAdder::reset);
        rejected.reset();
    }

    /** {"authorize": n, "capture": n, "void": n, "refund": n, "status": n, "rejected_503": n} */
    Map<String, Long> snapshot() {
        Map<String, Long> out = new LinkedHashMap<>();
        received.forEach((op, n) -> out.put(op.name().toLowerCase(Locale.ROOT), n.sum()));
        out.put("rejected_503", rejected.sum());
        return out;
    }
}
