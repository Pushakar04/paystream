package com.paystream.recon.ingest;

import com.paystream.recon.ReconProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Takes new activity files from the files directory, in business-date order, each exactly once
 * (P9-8, P9-9):
 *
 * <ul>
 *   <li>only closed files ({@code activity-<date>.csv}); a {@code .part} file is still being
 *       written and is ignored;
 *   <li>the same date again with the same bytes: no-op. With different bytes: refused and counted
 *       ({@code reason=conflict}); a corrected file is a manual decision;
 *   <li>the trailer is checked before any record is used; a malformed file is refused whole ({@code
 *       reason=malformed}) and ingestion waits for a good file for that date;
 *   <li>dates go in order with no gap: after D, only D+1. A later file waits ({@code
 *       paystream.recon.files.waiting} = 1), because "absent from D+1" means nothing while D+1
 *       hasn't been read.
 * </ul>
 *
 * A refused file is counted once per content (sha256), not on every poll.
 */
@Service
public class Ingestor {

    private static final Logger log = LoggerFactory.getLogger(Ingestor.class);

    /** What one pass did. */
    public record Outcome(int ingested, Optional<LocalDate> newest, boolean waiting) {}

    private final Path dir;
    private final FileStore store;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Set<String> refused = new HashSet<>();
    private final AtomicInteger waiting = new AtomicInteger();

    public Ingestor(
            ReconProperties properties, FileStore store, MeterRegistry meters, Clock clock) {
        this.dir = properties.filesDir();
        this.store = store;
        this.meters = meters;
        this.clock = clock;
        meters.gauge("paystream.recon.files.waiting", waiting);
    }

    public synchronized Outcome ingestNew() {
        Optional<LocalDate> newest = store.range().map(r -> r[1]);
        int ingested = 0;
        boolean blocked = false;
        for (Map.Entry<LocalDate, Path> e : closedFiles().entrySet()) {
            LocalDate date = e.getKey();
            Path file = e.getValue();
            byte[] bytes = read(file);
            String sha = ActivityFileParser.sha256(bytes);
            Optional<FileStore.Ingested> existing = store.byDate(date);
            if (existing.isPresent()) {
                if (!existing.get().sha256().equals(sha)) {
                    refuse(sha, "conflict", file, "a different file for an ingested date");
                }
                continue;
            }
            if (newest.isPresent() && date.isBefore(newest.get())) {
                refuse(sha, "out_of_order", file, "older than the newest ingested date");
                continue;
            }
            if (newest.isPresent() && !date.equals(newest.get().plusDays(1))) {
                log.warn(
                        "Activity file {} waits: the file for {} hasn't arrived",
                        file.getFileName(),
                        newest.get().plusDays(1));
                blocked = true;
                break;
            }
            ActivityFile parsed;
            try {
                parsed = ActivityFileParser.parse(date, bytes);
            } catch (MalformedActivityFileException ex) {
                refuse(sha, "malformed", file, ex.getMessage());
                blocked = true;
                break;
            }
            try {
                store.ingest(parsed, file.getFileName().toString(), clock.instant());
            } catch (DuplicateKeyException ex) {
                // another instance took it first (same date), or a request id is already filed
                refuse(sha, "duplicate", file, ex.getMostSpecificCause().getMessage());
                blocked = true;
                break;
            }
            meters.counter("paystream.recon.files.ingested").increment();
            log.info(
                    "Ingested activity file {}: {} records, amount sum {}",
                    file.getFileName(),
                    parsed.records().size(),
                    parsed.amountSum());
            newest = Optional.of(date);
            ingested++;
        }
        waiting.set(blocked ? 1 : 0);
        return new Outcome(ingested, newest, blocked);
    }

    private TreeMap<LocalDate, Path> closedFiles() {
        TreeMap<LocalDate, Path> files = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                LocalDate date = ActivityFileParser.businessDate(p.getFileName().toString());
                if (date != null) {
                    files.put(date, p);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void refuse(String sha, String reason, Path file, String why) {
        if (refused.add(reason + ":" + sha)) {
            meters.counter("paystream.recon.files.rejected", "reason", reason).increment();
            log.error("Activity file {} refused ({}): {}", file.getFileName(), reason, why);
        }
    }
}
