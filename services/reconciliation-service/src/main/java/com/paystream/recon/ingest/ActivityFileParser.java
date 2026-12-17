package com.paystream.recon.ingest;

import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a closed activity file (phase-09 §2.7) all or nothing.
 *
 * <pre>
 * request_id,operation,status,amount,currency,acquirer_reference,processed_at,authorization_code,
 *   card_brand,card_last4,decline_code,parent_request_id,request_hash
 * pay_…:capture:1,capture,SUCCEEDED,125000,INR,acq_…,2026-12-20T10:15:30.410Z,,,,,pay_…:authorize:1,…
 * TRAILER,&lt;record count&gt;,&lt;sum of amounts&gt;
 * </pre>
 *
 * <p>The file is the bank's contract, not shared code: this parser does not use the simulator's
 * classes. Anything unexpected rejects the whole file: a wrong header, a row with the wrong number
 * of fields, an unknown operation or status, a request id that isn't a Paystream one, a repeated
 * request id, a missing trailer or one that doesn't match the rows (a truncated or half-copied
 * file), anything after the trailer. Line endings may be LF or CRLF.
 */
public final class ActivityFileParser {

    public static final String HEADER =
            "request_id,operation,status,amount,currency,acquirer_reference,processed_at,"
                    + "authorization_code,card_brand,card_last4,decline_code,parent_request_id,"
                    + "request_hash";

    private static final int FIELDS = 13;
    private static final Pattern FILE_NAME =
            Pattern.compile("^activity-(\\d{4}-\\d{2}-\\d{2})\\.csv$");
    private static final Pattern PAYMENT_PART = Pattern.compile("^([^:]+):");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Set<String> OPERATIONS = Set.of("authorize", "capture", "void", "refund");
    private static final Set<String> STATUSES = Set.of("APPROVED", "SUCCEEDED", "DECLINED");

    private ActivityFileParser() {}

    /**
     * @return the business date a closed file's name says, or {@code null} for any other name
     *     ({@code .part} files, which are still being written, included)
     */
    public static LocalDate businessDate(String fileName) {
        Matcher m = FILE_NAME.matcher(fileName);
        if (!m.matches()) {
            return null;
        }
        try {
            return LocalDate.parse(m.group(1));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ActivityFile parse(LocalDate businessDate, byte[] bytes) {
        String text = utf8(bytes);
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.getLast().isEmpty()) {
            lines.removeLast(); // the newline that ends the last line
        }
        lines.replaceAll(l -> l.endsWith("\r") ? l.substring(0, l.length() - 1) : l);
        if (lines.isEmpty() || !lines.getFirst().equals(HEADER)) {
            throw new MalformedActivityFileException(
                    "the header is missing or not the expected one");
        }
        String trailer = lines.getLast();
        if (lines.size() < 2 || !trailer.startsWith("TRAILER,")) {
            throw new MalformedActivityFileException(
                    "no trailer as the last line: the file is truncated or still being written");
        }
        List<FileRecord> records = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long sum = 0;
        for (int i = 1; i < lines.size() - 1; i++) {
            FileRecord r = row(lines.get(i), i + 1);
            if (!seen.add(r.requestId())) {
                throw new MalformedActivityFileException(
                        "line " + (i + 1) + ": request id " + r.requestId() + " appears twice");
            }
            records.add(r);
            sum = Math.addExact(sum, r.amount() == null ? 0 : r.amount());
        }
        String[] t = trailer.split(",", -1);
        if (t.length != 3) {
            throw new MalformedActivityFileException("the trailer must be TRAILER,<count>,<sum>");
        }
        long count = number(t[1], "trailer count");
        long trailerSum = number(t[2], "trailer sum");
        if (count != records.size() || trailerSum != sum) {
            throw new MalformedActivityFileException(
                    "the trailer says "
                            + count
                            + " records summing to "
                            + trailerSum
                            + ", the file has "
                            + records.size()
                            + " summing to "
                            + sum);
        }
        return new ActivityFile(businessDate, sha256(bytes), records, sum);
    }

    private static FileRecord row(String line, int lineNumber) {
        String[] f = line.split(",", -1);
        if (f.length != FIELDS) {
            throw bad(lineNumber, "expected " + FIELDS + " fields, found " + f.length);
        }
        String requestId = f[0];
        String operation = f[1];
        if (!OPERATIONS.contains(operation)) {
            throw bad(lineNumber, "unknown operation '" + operation + "'");
        }
        Matcher payment = PAYMENT_PART.matcher(requestId);
        try {
            if (!payment.find()) {
                throw new IllegalArgumentException("not <payment_id>:<operation>:<n>");
            }
            AcquirerRequestIds.check(
                    payment.group(1), requestId, AcquirerOperation.UNKNOWN, "request_id");
        } catch (IllegalArgumentException e) {
            throw bad(lineNumber, "request id '" + requestId + "': " + e.getMessage());
        }
        if (!requestId.split(":")[1].equals(operation)) {
            throw bad(lineNumber, "the request id is not for operation '" + operation + "'");
        }
        String status = f[2];
        if (!STATUSES.contains(status)) {
            throw bad(lineNumber, "unknown status '" + status + "'");
        }
        Long amount = f[3].isEmpty() ? null : number(f[3], "line " + lineNumber + " amount");
        String currency = f[4].isEmpty() ? null : f[4];
        if (currency != null && !CURRENCY.matcher(currency).matches()) {
            throw bad(lineNumber, "currency '" + currency + "'");
        }
        Instant processedAt;
        try {
            processedAt = Instant.parse(f[6]);
        } catch (DateTimeParseException e) {
            throw bad(lineNumber, "processed_at '" + f[6] + "'");
        }
        return new FileRecord(
                requestId,
                payment.group(1),
                operation,
                status,
                amount,
                currency,
                f[5].isEmpty() ? null : f[5],
                processedAt,
                blankToNull(f[7]),
                blankToNull(f[8]),
                blankToNull(f[9]),
                blankToNull(f[10]));
    }

    private static String blankToNull(String v) {
        return v.isEmpty() ? null : v;
    }

    private static long number(String value, String what) {
        try {
            long n = Long.parseLong(value);
            if (n < 0) {
                throw new NumberFormatException();
            }
            return n;
        } catch (NumberFormatException e) {
            throw new MalformedActivityFileException(what + " '" + value + "' is not a count");
        }
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new MalformedActivityFileException("not UTF-8 text");
        }
    }

    private static MalformedActivityFileException bad(int line, String why) {
        return new MalformedActivityFileException("line " + line + ": " + why);
    }
}
