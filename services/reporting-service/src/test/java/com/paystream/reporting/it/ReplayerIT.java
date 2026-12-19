package com.paystream.reporting.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.reporting.infrastructure.Binary;
import com.paystream.reporting.ops.Replayer;
import com.paystream.reporting.ops.Replayer.Gap;
import com.paystream.reporting.projection.ProjectionStore;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The gap rule of the replay (phase-12 §14.1 #2), made deterministic: the archive is written by
 * hand with chosen {@code seq} values, as if the transaction holding 3 committed after 4 and 5 were
 * visible. No consumer involved: the projection is the live table, empty at the start.
 */
class ReplayerIT extends AbstractReportingIT {

    @Autowired TransactionTemplate transactions;

    @Test
    void aSeqThatAppearsLaterIsReplayedFromTheGaps() {
        TestPayment p = new TestPayment(5_000, Instant.parse("2026-12-01T10:00:00Z"));
        List<EventEnvelope> life = p.capturedWithRefunds(100, 1_000);
        // seq 1..9 hold the payment's 9 events, but 3 is not visible yet (in flight).
        for (int i = 0; i < life.size(); i++) {
            if (i != 2) {
                archive(i + 1, life.get(i));
            }
        }
        Replayer replayer = new Replayer(jdbc, transactions, CODEC);
        ProjectionStore target =
                new ProjectionStore(jdbc, "payment_read_model", "merchant_stats_15m");

        Replayer.Result bulk = replayer.replay(target, 0);

        assertThat(bulk.events()).isEqualTo(life.size() - 1);
        assertThat(bulk.lastSeq()).isEqualTo(life.size());
        assertThat(bulk.gaps()).containsExactly(new Gap(3, 3));
        assertThat(row(p.payment).amountAuthorized()).isZero(); // authorized is the missing one

        archive(3, life.get(2)); // the late commit
        archive(12, p.ledgerRefund(PublicIds.newId(IdPrefix.REFUND), 10)); // 10, 11 burnt
        assertThat(replayer.replayGaps(target, bulk.gaps())).isEqualTo(1);
        Replayer.Result tail = replayer.replay(target, bulk.lastSeq());

        assertThat(tail.events()).isEqualTo(1);
        assertThat(tail.gaps()).containsExactly(new Gap(10, 11));
        assertThat(row(p.payment).amountAuthorized()).isEqualTo(5_000);
        assertThat(row(p.payment).status()).isEqualTo("PARTIALLY_REFUNDED");
    }

    @Test
    void anEmptyArchiveReplaysNothing() {
        Replayer.Result r =
                new Replayer(jdbc, transactions, CODEC)
                        .replay(
                                new ProjectionStore(
                                        jdbc, "payment_read_model", "merchant_stats_15m"),
                                0);
        assertThat(r).isEqualTo(new Replayer.Result(0, 0, List.of()));
    }

    private void archive(long seq, EventEnvelope e) {
        jdbc.update(
                "INSERT INTO event_log (seq, event_id, topic, kafka_partition, kafka_offset,"
                        + " event_type, event_version, aggregate_id, merchant_id, occurred_at,"
                        + " received_at, payload) VALUES (?, ?, 't', 0, ?, ?, ?, ?, ?, ?, ?, ?)",
                seq,
                Binary.bytes(PublicIds.decode(IdPrefix.EVENT, e.eventId())),
                seq,
                e.eventType(),
                e.eventVersion(),
                Binary.bytes(PublicIds.decode(IdPrefix.PAYMENT, paymentOf(e))),
                Binary.bytes(PublicIds.decode(IdPrefix.MERCHANT, e.merchantId())),
                Timestamp.from(e.occurredAt()),
                Timestamp.from(e.occurredAt()),
                new EventCodec().encode(e));
    }

    private static String paymentOf(EventEnvelope e) {
        return PublicIds.encode(
                IdPrefix.PAYMENT, com.paystream.reporting.projection.Projector.paymentId(e));
    }
}
