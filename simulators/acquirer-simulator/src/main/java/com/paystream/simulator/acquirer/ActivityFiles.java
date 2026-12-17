package com.paystream.simulator.acquirer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The bank's daily activity file, which is also its memory (Phase 9 design §2.7, P9-7, P9-9).
 *
 * <ul>
 *   <li>Every operation the bank records is appended, at that moment, to {@code activity-<business
 *       date>.csv.part}, and flushed before the caller gets an answer.
 *   <li>{@link #close} adds the trailer {@code TRAILER,<records>,<sum of amounts>} and renames the
 *       file to {@code activity-<date>.csv}. A rename within one directory is atomic: a reader sees
 *       no file or a whole one, never half of it.
 *   <li>The business date is the UTC date of the operation, except that a closed day takes nothing
 *       more: an operation after its day was closed belongs to the next open day, like a real
 *       acquirer's cut-off. This is the case reconciliation's D+1 rule exists for (§2.10).
 *   <li>{@link #readAll} gives every record back, oldest day first, so the simulator can rebuild
 *       its books after a restart.
 * </ul>
 *
 * <p>No card data: request ids, amounts, references, the card's brand and last 4 (what a real
 * report shows), and a hash of the request (the simulator's idempotency check). Values never
 * contain commas or line breaks (they are ids and codes; {@link #append} refuses anything else), so
 * no CSV quoting is needed.
 */
public final class ActivityFiles {

    static final String HEADER =
            "request_id,operation,status,amount,currency,acquirer_reference,processed_at,"
                    + "authorization_code,card_brand,card_last4,decline_code,parent_request_id,"
                    + "request_hash";

    private static final Pattern NAME =
            Pattern.compile("^activity-(\\d{4}-\\d{2}-\\d{2})\\.csv(\\.part)?$");

    /** One line of the file. Nullable fields are written empty. */
    public record Record(
            String requestId,
            String operation,
            String status,
            Long amount,
            String currency,
            String acquirerReference,
            Instant processedAt,
            String authorizationCode,
            String cardBrand,
            String cardLast4,
            String declineCode,
            String parentRequestId,
            String requestHash) {

        String toLine() {
            return String.join(
                    ",",
                    value(requestId),
                    value(operation),
                    value(status),
                    amount == null ? "" : amount.toString(),
                    value(currency),
                    value(acquirerReference),
                    processedAt.toString(),
                    value(authorizationCode),
                    value(cardBrand),
                    value(cardLast4),
                    value(declineCode),
                    value(parentRequestId),
                    value(requestHash));
        }

        static Record parse(String line) {
            String[] f = line.split(",", -1);
            if (f.length != 13) {
                throw new IllegalStateException("activity line has " + f.length + " fields");
            }
            return new Record(
                    f[0],
                    f[1],
                    f[2],
                    f[3].isEmpty() ? null : Long.parseLong(f[3]),
                    blankToNull(f[4]),
                    blankToNull(f[5]),
                    Instant.parse(f[6]),
                    blankToNull(f[7]),
                    blankToNull(f[8]),
                    blankToNull(f[9]),
                    blankToNull(f[10]),
                    blankToNull(f[11]),
                    blankToNull(f[12]));
        }

        private static String value(String v) {
            if (v == null) {
                return "";
            }
            if (v.indexOf(',') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("activity value with a comma or line break");
            }
            return v;
        }

        private static String blankToNull(String v) {
            return v.isEmpty() ? null : v;
        }
    }

    private final Path dir;

    /** Open days: business date → record count and amount sum so far. */
    private final TreeMap<LocalDate, long[]> open = new TreeMap<>();

    private LocalDate lastClosed;

    public ActivityFiles(Path dir) {
        this.dir = dir;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        scan();
    }

    /**
     * Appends {@code r}, flushed to disk before returning.
     *
     * @return the business date it was filed under
     */
    public synchronized LocalDate append(Record r) {
        LocalDate date = r.processedAt().atZone(ZoneOffset.UTC).toLocalDate();
        if (lastClosed != null && !date.isAfter(lastClosed)) {
            date = lastClosed.plusDays(1); // after the cut-off: the next open day
        }
        Path part = dir.resolve(name(date) + ".part");
        try {
            boolean fresh = !Files.exists(part);
            try (BufferedWriter w =
                    Files.newBufferedWriter(
                            part,
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND,
                            StandardOpenOption.SYNC)) {
                if (fresh) {
                    w.write(HEADER);
                    w.newLine();
                }
                w.write(r.toLine());
                w.newLine();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("could not record " + r.requestId(), e);
        }
        long[] totals = open.computeIfAbsent(date, d -> new long[2]);
        totals[0]++;
        totals[1] += r.amount() == null ? 0 : r.amount();
        return date;
    }

    /**
     * Seals the file of {@code date}: trailer, then the atomic rename. Closing a day with no
     * activity writes an empty file (header and {@code TRAILER,0,0}): "nothing happened" is a fact
     * reconciliation needs too. Days are sealed in order and none is skipped: days between the last
     * closed one and {@code date} are sealed first (a bank sends a file every business day, and
     * reconciliation waits for a missing one, phase-09 §2.10). Closing a closed day does nothing.
     *
     * @return the closed file
     */
    public synchronized Path close(LocalDate date) {
        Path closed = dir.resolve(name(date));
        if (Files.exists(closed)) {
            return closed;
        }
        if (lastClosed != null && date.isBefore(lastClosed)) {
            throw new IllegalStateException(
                    "days close in order: " + date + " is before " + lastClosed);
        }
        LocalDate first =
                lastClosed != null
                        ? lastClosed.plusDays(1)
                        : open.isEmpty() ? date : open.firstKey();
        for (LocalDate d = first; d.isBefore(date); d = d.plusDays(1)) {
            seal(d);
        }
        return seal(date);
    }

    private Path seal(LocalDate date) {
        Path closed = dir.resolve(name(date));
        Path part = dir.resolve(name(date) + ".part");
        long[] totals = open.getOrDefault(date, new long[2]);
        try {
            if (!Files.exists(part)) {
                Files.writeString(part, HEADER + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            Files.writeString(
                    part,
                    "TRAILER," + totals[0] + "," + totals[1] + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.APPEND,
                    StandardOpenOption.SYNC);
            Files.move(part, closed, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("could not close " + date, e);
        }
        open.remove(date);
        lastClosed = date;
        return closed;
    }

    /**
     * The day-close schedule: seals every day before {@code today} that isn't sealed yet, empty
     * ones included. Before the first operation ever there is nothing to seal.
     *
     * @return the newest file sealed, if any
     */
    public synchronized Optional<Path> closeBefore(LocalDate today) {
        LocalDate yesterday = today.minusDays(1);
        boolean started = lastClosed != null || !open.isEmpty();
        boolean due =
                lastClosed != null
                        ? lastClosed.isBefore(yesterday)
                        : !open.isEmpty() && open.firstKey().isBefore(today);
        return started && due ? Optional.of(close(yesterday)) : Optional.empty();
    }

    /** Every record ever filed, oldest day first, each day in file order (for the restart). */
    public synchronized List<Record> readAll() {
        List<Record> all = new ArrayList<>();
        for (Path file : files().values()) {
            try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
                lines.skip(1)
                        .filter(l -> !l.isBlank() && !l.startsWith("TRAILER,"))
                        .map(Record::parse)
                        .forEach(all::add);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return all;
    }

    /** Test hook ({@code /_sim/reset}): forget every file. */
    public synchronized void deleteAll() {
        for (Path file : files().values()) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        open.clear();
        lastClosed = null;
    }

    public Optional<LocalDate> lastClosed() {
        synchronized (this) {
            return Optional.ofNullable(lastClosed);
        }
    }

    /** Rebuilds the open days' totals and the last closed day from the directory. */
    private void scan() {
        for (Map.Entry<LocalDate, Path> e : files().entrySet()) {
            if (e.getValue().getFileName().toString().endsWith(".part")) {
                long[] totals = new long[2];
                try (Stream<String> lines = Files.lines(e.getValue(), StandardCharsets.UTF_8)) {
                    lines.skip(1)
                            .filter(l -> !l.isBlank())
                            .map(Record::parse)
                            .forEach(r -> {
                                totals[0]++;
                                totals[1] += r.amount() == null ? 0 : r.amount();
                            });
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
                open.put(e.getKey(), totals);
            } else if (lastClosed == null || e.getKey().isAfter(lastClosed)) {
                lastClosed = e.getKey();
            }
        }
    }

    /** Date → file, closed or open (a day is never both: close renames). */
    private Map<LocalDate, Path> files() {
        Map<LocalDate, Path> files = new TreeMap<>();
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                Matcher m = NAME.matcher(p.getFileName().toString());
                if (m.matches()) {
                    files.put(LocalDate.parse(m.group(1)), p);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    static String name(LocalDate date) {
        return "activity-" + date + ".csv";
    }
}
