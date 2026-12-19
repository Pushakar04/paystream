package com.paystream.reporting.ops;

import com.paystream.events.DecodeResult;
import com.paystream.events.EventCodec;
import com.paystream.reporting.projection.ProjectionStore;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Replays {@code event_log} into a projection, in {@code seq} order, through the same {@link
 * ProjectionStore} code the consumer uses (phase-12 §2.10). One transaction per page.
 *
 * <p>Gaps: {@code seq} is AUTO_INCREMENT, and a transaction can take a number and commit after a
 * higher one is visible. Every number below the highest read that wasn't read is noted as a gap;
 * {@link #replayGaps} later replays those that have appeared (§14.1 #2). A number burnt by a
 * duplicate insert stays a gap forever and is harmless.
 */
public final class Replayer {

    /** Inclusive range of {@code seq} values not seen. */
    public record Gap(long from, long to) {}

    /**
     * @param events events applied
     * @param lastSeq the highest {@code seq} applied (the start value if none)
     * @param gaps numbers below {@code lastSeq} that weren't there
     */
    public record Result(long events, long lastSeq, List<Gap> gaps) {}

    static final int PAGE = 500;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final EventCodec codec;

    public Replayer(JdbcTemplate jdbc, TransactionTemplate transactions, EventCodec codec) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.codec = codec;
    }

    /** Every event with {@code seq > afterSeq}, until there are no more. */
    public Result replay(ProjectionStore target, long afterSeq) {
        long last = afterSeq;
        long events = 0;
        List<Gap> gaps = new ArrayList<>();
        while (true) {
            List<Row> page =
                    jdbc.query(
                            "SELECT seq, payload FROM event_log WHERE seq > ? ORDER BY seq LIMIT ?",
                            (rs, n) -> new Row(rs.getLong(1), rs.getBytes(2)),
                            last,
                            PAGE);
            if (page.isEmpty()) {
                return new Result(events, last, gaps);
            }
            for (Row r : page) {
                if (r.seq() > last + 1) {
                    gaps.add(new Gap(last + 1, r.seq() - 1));
                }
                last = r.seq();
            }
            apply(target, page);
            events += page.size();
        }
    }

    /** The events that have appeared in {@code gaps} since they were noted. */
    public long replayGaps(ProjectionStore target, List<Gap> gaps) {
        long events = 0;
        for (Gap g : gaps) {
            List<Row> rows =
                    jdbc.query(
                            "SELECT seq, payload FROM event_log WHERE seq BETWEEN ? AND ?"
                                    + " ORDER BY seq",
                            (rs, n) -> new Row(rs.getLong(1), rs.getBytes(2)),
                            g.from(),
                            g.to());
            if (!rows.isEmpty()) {
                apply(target, rows);
                events += rows.size();
            }
        }
        return events;
    }

    private void apply(ProjectionStore target, List<Row> rows) {
        transactions.executeWithoutResult(status -> {
            for (Row r : rows) {
                if (!(codec.decode(r.payload()) instanceof DecodeResult.Decoded d)) {
                    // It was decoded and applied when archived: this build can't read it.
                    throw new IllegalStateException(
                            "event_log seq " + r.seq() + " can't be decoded by this build");
                }
                target.project(d.envelope());
            }
        });
    }

    private record Row(long seq, byte[] payload) {}
}
