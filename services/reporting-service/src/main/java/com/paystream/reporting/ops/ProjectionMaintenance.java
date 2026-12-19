package com.paystream.reporting.ops;

import static com.paystream.reporting.projection.ProjectionConfig.LIVE_ROWS;
import static com.paystream.reporting.projection.ProjectionConfig.LIVE_STATS;

import com.paystream.events.EventCodec;
import com.paystream.reporting.ops.TableChecksum.Difference;
import com.paystream.reporting.ops.TableChecksum.Summary;
import com.paystream.reporting.projection.ProjectionLock;
import com.paystream.reporting.projection.ProjectionStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Verify and rebuild the read models from {@code event_log} (phase-12 §2.10, P12-8; mechanism
 * §14.1). One run at a time across all instances; a second request is answered "busy".
 *
 * <ul>
 *   <li><b>verify</b>: hold the projection lock (no consumer transaction in flight anywhere),
 *       replay the whole archive into shadow tables, compare them with the live ones, drop them.
 *       The live tables are not changed. Consumers wait while it runs.
 *   <li><b>rebuild</b>: replay into shadow tables while the consumers go on; then take the lock,
 *       replay what arrived meanwhile (and the gaps), swap shadow and live with one {@code RENAME
 *       TABLE}, drop the old tables, release. Consumers wait only for the tail and the swap.
 * </ul>
 */
@Service
public class ProjectionMaintenance {

    public static final String SUFFIX_REBUILD = "_rebuild";
    public static final String SUFFIX_OLD = "_old";
    static final int MAX_DIFFERENCES = 100;
    static final List<String> TABLES = List.of(LIVE_ROWS, LIVE_STATS);

    private static final Logger log = LoggerFactory.getLogger(ProjectionMaintenance.class);

    /**
     * What a run did.
     *
     * @param status {@code ok}, {@code differences}, {@code swapped} or {@code busy}
     * @param events events replayed (rebuild: bulk + tail)
     * @param tailEvents rebuild: replayed while the lock was held
     * @param lastSeq the archive position the result is valid for
     * @param live verify: the live tables
     * @param rebuilt verify: the shadow tables
     * @param differences verify: at most 100 rows per table and kind
     */
    public record Result(
            String action,
            String status,
            long events,
            long tailEvents,
            long lastSeq,
            List<Summary> live,
            List<Summary> rebuilt,
            List<Difference> differences,
            long durationMs,
            long lockedMs) {

        static Result busy(String action) {
            return new Result(action, "busy", 0, 0, 0, List.of(), List.of(), List.of(), 0, 0);
        }
    }

    private final JdbcTemplate jdbc; // the service's: statements under its 5 s timeout
    private final JdbcTemplate ops; // whole-table reads and DDL: no timeout
    private final ProjectionLock lock;
    private final Replayer replayer;
    private final Clock clock;

    public ProjectionMaintenance(
            JdbcTemplate jdbc,
            DataSource dataSource,
            ProjectionLock lock,
            TransactionTemplate transactions,
            EventCodec codec,
            Clock clock) {
        this.jdbc = jdbc;
        // A checksum reads a whole table and RENAME may wait for readers: P11-7's 5 s statement
        // timeout is for request paths, not for an operator's maintenance run.
        this.ops = new JdbcTemplate(dataSource);
        this.lock = lock;
        this.replayer = new Replayer(ops, transactions, codec);
        this.clock = clock;
    }

    public Result verify() {
        Instant started = clock.instant();
        try (ProjectionLock.Session session = lock.open()) {
            if (!session.claim()) {
                return Result.busy("verify");
            }
            session.lockProjections();
            Instant locked = clock.instant();
            try {
                ProjectionStore shadow = createShadow();
                Replayer.Result replay = replayer.replay(shadow, 0);
                List<Summary> live = new ArrayList<>();
                List<Summary> rebuilt = new ArrayList<>();
                List<Difference> differences = new ArrayList<>();
                for (String table : TABLES) {
                    live.add(TableChecksum.of(ops, table));
                    rebuilt.add(TableChecksum.of(ops, table + SUFFIX_REBUILD));
                    differences.addAll(
                            TableChecksum.differences(
                                    ops, table, table + SUFFIX_REBUILD, MAX_DIFFERENCES));
                }
                boolean same = differences.isEmpty() && live.equals(renamed(rebuilt));
                Result result =
                        new Result(
                                "verify",
                                same ? "ok" : "differences",
                                replay.events(),
                                0,
                                replay.lastSeq(),
                                live,
                                rebuilt,
                                differences,
                                millis(started),
                                millis(locked));
                log.info(
                        "Projection verify: {}, {} events, {} differences, {} ms",
                        result.status(),
                        result.events(),
                        differences.size(),
                        result.durationMs());
                return result;
            } finally {
                dropShadow();
            }
        }
    }

    public Result rebuild() {
        Instant started = clock.instant();
        try (ProjectionLock.Session session = lock.open()) {
            if (!session.claim()) {
                return Result.busy("rebuild");
            }
            boolean swapped = false;
            try {
                ProjectionStore shadow = createShadow();
                Replayer.Result bulk = replayer.replay(shadow, 0); // consumers keep going
                session.lockProjections();
                Instant locked = clock.instant();
                long fromGaps = replayer.replayGaps(shadow, bulk.gaps());
                Replayer.Result tail = replayer.replay(shadow, bulk.lastSeq());
                swap();
                swapped = true;
                long lockedMs = millis(locked);
                session.unlockProjections();
                long tailEvents = fromGaps + tail.events();
                log.info(
                        "Projection rebuild: swapped, {} events ({} under the lock, {} ms locked)",
                        bulk.events() + tailEvents,
                        tailEvents,
                        lockedMs);
                return new Result(
                        "rebuild",
                        "swapped",
                        bulk.events() + tailEvents,
                        tailEvents,
                        tail.lastSeq(),
                        List.of(),
                        List.of(),
                        List.of(),
                        millis(started),
                        lockedMs);
            } finally {
                if (!swapped) {
                    dropShadow();
                }
            }
        }
    }

    /** Empty shadow tables with the live tables' current shape (indexes and checks included). */
    private ProjectionStore createShadow() {
        dropShadow(); // a run that died half-way may have left them
        for (String table : TABLES) {
            ops.execute("CREATE TABLE " + table + SUFFIX_REBUILD + " LIKE " + table);
        }
        return new ProjectionStore(jdbc, LIVE_ROWS + SUFFIX_REBUILD, LIVE_STATS + SUFFIX_REBUILD);
    }

    private void dropShadow() {
        for (String table : TABLES) {
            ops.execute("DROP TABLE IF EXISTS " + table + SUFFIX_REBUILD);
        }
    }

    /**
     * One statement for both tables: readers see either all old or all new tables, never a mix.
     * Readers of the API wait for the metadata lock for the instant the rename takes.
     */
    private void swap() {
        List<String> renames = new ArrayList<>();
        for (String table : TABLES) {
            renames.add(table + " TO " + table + SUFFIX_OLD);
            renames.add(table + SUFFIX_REBUILD + " TO " + table);
        }
        ops.execute("RENAME TABLE " + String.join(", ", renames));
        ops.execute(
                "DROP TABLE "
                        + String.join(", ", TABLES.stream().map(t -> t + SUFFIX_OLD).toList()));
    }

    /** The shadow summaries under the live names, for comparing checksums. */
    private static List<Summary> renamed(List<Summary> rebuilt) {
        return rebuilt.stream()
                .map(s -> new Summary(s.table().replace(SUFFIX_REBUILD, ""), s.rows(), s.sha256()))
                .toList();
    }

    private long millis(Instant from) {
        return Duration.between(from, clock.instant()).toMillis();
    }
}
