package com.paystream.test.outbox;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Reads a service's {@code outbox_events} back as decoded envelopes, for producer tests. */
public final class OutboxTable {

    private static final EventCodec CODEC = new EventCodec();

    private OutboxTable() {}

    /** Events of one aggregate, in publish (id) order. */
    public static List<EventEnvelope> events(JdbcTemplate jdbc, IdPrefix prefix, String publicId) {
        return jdbc.query(
                "SELECT payload FROM outbox_events WHERE aggregate_id = ? ORDER BY id",
                (rs, n) -> decode(rs.getBytes("payload")),
                bytes(PublicIds.decode(prefix, publicId)));
    }

    public static int count(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class);
    }

    public static EventEnvelope decode(byte[] payload) {
        DecodeResult result = CODEC.decode(payload);
        if (result instanceof DecodeResult.Decoded(EventEnvelope envelope)) {
            return envelope;
        }
        throw new AssertionError("outbox payload does not decode: " + result);
    }

    private static byte[] bytes(UUID u) {
        return ByteBuffer.allocate(16)
                .putLong(u.getMostSignificantBits())
                .putLong(u.getLeastSignificantBits())
                .array();
    }
}
