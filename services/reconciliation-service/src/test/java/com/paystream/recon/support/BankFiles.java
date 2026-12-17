package com.paystream.recon.support;

import com.paystream.recon.ingest.ActivityFileParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Activity files as the simulator writes them (phase-09 §2.7). */
public final class BankFiles {

    /** One record: an approval with its code and card, a decline with its reason. */
    public static String row(String requestId, String status, Long amount, Instant processedAt) {
        String operation = requestId.split(":")[1];
        boolean approval = "APPROVED".equals(status);
        return String.join(
                ",",
                requestId,
                operation,
                status,
                amount == null ? "" : amount.toString(),
                amount == null ? "" : "INR",
                "acq_" + operation,
                processedAt.toString(),
                approval ? "A1B2C3" : "",
                approval ? "visa" : "",
                approval ? "4242" : "",
                "DECLINED".equals(status) ? "do_not_honor" : "",
                "",
                "");
    }

    /** Header, rows, and the trailer that matches them. */
    public static String content(List<String> rows) {
        long sum =
                rows.stream()
                        .map(r -> r.split(",", -1)[3])
                        .filter(a -> !a.isEmpty())
                        .mapToLong(Long::parseLong)
                        .sum();
        StringBuilder s = new StringBuilder(ActivityFileParser.HEADER).append('\n');
        rows.forEach(r -> s.append(r).append('\n'));
        return s.append("TRAILER,")
                .append(rows.size())
                .append(',')
                .append(sum)
                .append('\n')
                .toString();
    }

    /** Writes {@code activity-<date>.csv} the way the simulator does: .part, then rename. */
    public static Path write(Path dir, LocalDate date, String content) {
        try {
            Path part = dir.resolve("activity-" + date + ".csv.part");
            java.nio.file.Files.writeString(part, content, StandardCharsets.UTF_8);
            return java.nio.file.Files.move(
                    part,
                    dir.resolve("activity-" + date + ".csv"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private BankFiles() {}
}
